package com.bibliogest.backend;

import com.bibliogest.backend.repository.ReservaRepository;
import com.bibliogest.backend.service.NotificacionService;
import com.bibliogest.backend.service.ReservaService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import javax.sql.DataSource;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.StreamSupport;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.doAnswer;

@EnabledIfSystemProperty(named = "f10.mysql.port", matches = "[0-9]+")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
    "server.address=127.0.0.1",
    "spring.jpa.hibernate.ddl-auto=validate",
    "spring.jpa.database-platform=com.bibliogest.backend.config.TiDBCompatibleDialect",
    "spring.jpa.show-sql=false",
    "spring.sql.init.mode=never"
})
class SeleccionEjemplarRetiroTests {

    private static final String CLAVE_FICTICIA = UUID.randomUUID().toString();
    private static final AtomicLong IDS = new AtomicLong(System.currentTimeMillis());
    private final HttpClient http = HttpClient.newHttpClient();

    @LocalServerPort int puerto;
    @Autowired JdbcTemplate jdbc;
    @Autowired DataSource dataSource;
    @Autowired ObjectMapper json;
    @Autowired PasswordEncoder passwordEncoder;
    @Autowired ReservaService reservaService;
    @Autowired ReservaRepository reservaRepository;
    @MockitoSpyBean NotificacionService notificaciones;

    private long libro, otroLibro, original, alternativa;
    private long lector, otroLector, bibliotecario, reserva;

    @DynamicPropertySource
    static void baseAislada(DynamicPropertyRegistry propiedades) {
        propiedades.add("spring.datasource.url", () -> "jdbc:mysql://127.0.0.1:"
            + System.getProperty("f10.mysql.port") + "/bibliogest_f10");
        propiedades.add("spring.datasource.username", () -> "root");
        propiedades.add("spring.datasource.password", () -> "");
    }

    @BeforeEach
    void crearEscenario() {
        assertThat(jdbc.queryForObject("SELECT DATABASE()", String.class)).isEqualTo("bibliogest_f10");
        long categoria = IDS.incrementAndGet();
        jdbc.update("INSERT INTO categoria (id_categoria,nombre) VALUES (?,?)", categoria, "F10");
        libro = insertarLibro(categoria);
        otroLibro = insertarLibro(categoria);
        String clave = passwordEncoder.encode(CLAVE_FICTICIA);
        lector = insertarUsuario("LECTOR", clave);
        otroLector = insertarUsuario("LECTOR", clave);
        bibliotecario = insertarUsuario("BIBLIOTECARIO", clave);
        original = insertarEjemplar(libro, "RESERVADO", true);
        alternativa = insertarEjemplar(libro, "DISPONIBLE", true);
        reserva = insertarReserva(lector, original);
    }

    @Test
    void b01RetiraElOriginal() throws Exception {
        assertThat(retirar(reserva, original).statusCode()).isEqualTo(200);
        comprobarRetiro(reserva, original);
        assertThat(estadoEjemplar(alternativa)).isEqualTo("DISPONIBLE");
    }

    @Test
    void b02OfreceSoloElegiblesYRetiraLaAlternativa() throws Exception {
        long prestado = insertarEjemplar(libro, "PRESTADO", true);
        long reservado = insertarEjemplar(libro, "RESERVADO", true);
        long reservaAjena = insertarReserva(otroLector, reservado);
        long ajeno = insertarEjemplar(otroLibro, "DISPONIBLE", true);
        insertarEjemplar(libro, "DISPONIBLE", false);
        insertarEjemplar(libro, "EN_REPARACION", true);

        var respuesta = opciones(reserva, bibliotecario);
        assertThat(respuesta.statusCode()).isEqualTo(200);
        var disponibles = StreamSupport.stream(json.readTree(respuesta.body()).spliterator(), false).toList();
        assertThat(disponibles).extracting(e -> e.path("idEjemplar").asLong())
            .containsExactly(original, alternativa);
        assertThat(disponibles).extracting(e -> e.path("original").asBoolean()).containsExactly(true, false);
        assertThat(disponibles.get(0).path("codigoInventario").asString()).isEqualTo("F10-" + original);
        assertThat(disponibles.get(0).size()).isEqualTo(3);
        comprobarSinRetiro(reserva, original);

        assertThat(retirar(reserva, alternativa).statusCode()).isEqualTo(200);
        comprobarRetiro(reserva, alternativa);
        assertThat(estadoEjemplar(original)).isEqualTo("DISPONIBLE");
        comprobarSinRetiro(reservaAjena, reservado);
        assertThat(estadoEjemplar(prestado)).isEqualTo("PRESTADO");
        assertThat(estadoEjemplar(ajeno)).isEqualTo("DISPONIBLE");
    }

    @Test
    void b03RechazaOtroLibroYUnIdInexistente() throws Exception {
        long ajeno = insertarEjemplar(otroLibro, "DISPONIBLE", true);
        assertThat(retirar(reserva, ajeno).statusCode()).isEqualTo(409);
        assertThat(retirar(reserva, Long.MAX_VALUE).statusCode()).isEqualTo(409);
        comprobarSinRetiro(reserva, original);
        assertThat(estadoEjemplar(ajeno)).isEqualTo("DISPONIBLE");
    }

    @Test
    void b04RechazaCopiasInaptasYPrestamosActivos() throws Exception {
        long prestado = insertarEjemplar(libro, "PRESTADO", true);
        long inactivo = insertarEjemplar(libro, "DISPONIBLE", false);
        long reparacion = insertarEjemplar(libro, "EN_REPARACION", true);
        jdbc.update("""
            INSERT INTO prestamo (id_usuario,id_ejemplar,fecha_prestamo,fecha_devolucion_prevista,estado)
            VALUES (?,?,CURRENT_DATE,DATE_ADD(CURRENT_DATE, INTERVAL 7 DAY),'ACTIVO')
            """, otroLector, alternativa);

        for (long id : List.of(prestado, inactivo, reparacion, alternativa)) {
            assertThat(retirar(reserva, id).statusCode()).isEqualTo(409);
        }
        assertThat(json.readTree(opciones(reserva, bibliotecario).body()).size()).isEqualTo(1);
        comprobarSinRetiro(reserva, original);
        assertThat(estadoEjemplar(alternativa)).isEqualTo("DISPONIBLE");
        assertThat(cantidad("SELECT COUNT(*) FROM prestamo WHERE id_ejemplar=?", alternativa)).isEqualTo(1);
    }

    @Test
    void b05ProtegeOtraReservaAunqueElInventarioDigaDisponible() throws Exception {
        long originalAjeno = insertarEjemplar(libro, "RESERVADO", true);
        long otraReserva = insertarReserva(otroLector, originalAjeno);
        assertThat(retirar(reserva, originalAjeno).statusCode()).isEqualTo(409);
        jdbc.update("UPDATE ejemplar SET estado='DISPONIBLE' WHERE id_ejemplar=?", originalAjeno);
        assertThat(retirar(reserva, originalAjeno).statusCode()).isEqualTo(409);
        comprobarSinRetiro(reserva, original);
        assertThat(estadoReserva(otraReserva)).isEqualTo("APROBADA");
        assertThat(ejemplarReserva(otraReserva)).isEqualTo(originalAjeno);
        assertThat(cantidad("SELECT COUNT(*) FROM prestamo WHERE id_ejemplar=?", originalAjeno)).isZero();
    }

    @Test
    void b06RechazaReservaVencidaCanceladaRetiradaOPendiente() throws Exception {
        jdbc.update("UPDATE reserva SET fecha_vencimiento=? WHERE id_reserva=?",
            LocalDateTime.now().minusMinutes(1), reserva);
        assertThat(retirar(reserva, alternativa).statusCode()).isEqualTo(409);
        assertThat(opciones(reserva, bibliotecario).statusCode()).isEqualTo(409);
        comprobarSinRetiro(reserva, original);

        for (String estado : List.of("VENCIDA", "CANCELADA", "RETIRADA", "PENDIENTE")) {
            jdbc.update("UPDATE reserva SET estado=?, fecha_vencimiento=? WHERE id_reserva=?",
                estado, LocalDateTime.now().plusDays(1), reserva);
            assertThat(retirar(reserva, alternativa).statusCode()).isEqualTo(409);
            assertThat(estadoReserva(reserva)).isEqualTo(estado);
        }
        assertThat(ejemplarReserva(reserva)).isEqualTo(original);
        assertThat(estadoEjemplar(alternativa)).isEqualTo("DISPONIBLE");
        assertThat(cantidad("SELECT COUNT(*) FROM prestamo WHERE id_usuario=?", lector)).isZero();
    }

    @Test
    void b07ProtegeConsultaYConfirmacion() throws Exception {
        assertThat(opciones(reserva, lector).statusCode()).isEqualTo(403);
        assertThat(opciones(reserva, 0).statusCode()).isEqualTo(401);
        assertThat(peticion("PUT", ruta(reserva) + "/retirar", lector, datosRetiro(alternativa)).statusCode())
            .isEqualTo(403);
        assertThat(peticion("PUT", ruta(reserva) + "/retirar", 0, datosRetiro(alternativa)).statusCode())
            .isEqualTo(401);
        comprobarSinRetiro(reserva, original);
    }

    @Test
    void b08DosConfirmacionesSimultaneasDeLaMismaReserva() throws Exception {
        comprobarCarrera(reserva, reserva, alternativa);
        comprobarRetiro(reserva, alternativa);
        assertThat(estadoEjemplar(original)).isEqualTo("DISPONIBLE");
    }

    @Test
    void b09DosReservasCompitenPorLaMismaCopia() throws Exception {
        long originalAjeno = insertarEjemplar(libro, "RESERVADO", true);
        long otraReserva = insertarReserva(otroLector, originalAjeno);
        boolean ganoPrimera = comprobarCarrera(reserva, otraReserva, alternativa);
        comprobarRetiro(ganoPrimera ? reserva : otraReserva, alternativa);
        comprobarSinRetiro(ganoPrimera ? otraReserva : reserva, ganoPrimera ? originalAjeno : original);
        assertThat(estadoEjemplar(ganoPrimera ? original : originalAjeno)).isEqualTo("DISPONIBLE");
    }

    @Test
    void b10RevierteEscriturasYaEnviadasALaBase() throws Exception {
        var escriturasVerificadas = new AtomicBoolean();
        doAnswer(invocacion -> {
            reservaRepository.flush();
            comprobarRetiro(reserva, alternativa);
            assertThat(estadoEjemplar(original)).isEqualTo("DISPONIBLE");
            assertThat(cantidad("SELECT COUNT(*) FROM notificacion WHERE id_usuario=?", lector)).isEqualTo(1);
            escriturasVerificadas.set(true);
            throw new IllegalStateException("Fallo deliberado de F10 antes de la segunda notificación");
        }).when(notificaciones).generar(eq(lector), anyString(), anyString(),
            eq("RESERVA_RETIRADA"), eq("RESERVA"), eq(reserva), anyString());

        assertThat(retirar(reserva, alternativa).statusCode()).isEqualTo(500);
        assertThat(escriturasVerificadas).isTrue();
        comprobarSinRetiro(reserva, original);
        assertThat(estadoEjemplar(alternativa)).isEqualTo("DISPONIBLE");
        assertThat(cantidad("SELECT COUNT(*) FROM notificacion WHERE id_usuario=?", lector)).isZero();
    }

    @Test
    void b11DevuelveLaCopiaEntregada() throws Exception {
        assertThat(retirar(reserva, alternativa).statusCode()).isEqualTo(200);
        Long prestamo = idPrestamo(reserva);
        assertThat(peticion("PUT", "/api/prestamos/" + prestamo + "/devolver", bibliotecario, null).statusCode())
            .isEqualTo(200);
        assertThat(estadoEjemplar(alternativa)).isEqualTo("DISPONIBLE");
        assertThat(estadoEjemplar(original)).isEqualTo("DISPONIBLE");
        assertThat(jdbc.queryForObject("SELECT estado FROM prestamo WHERE id_prestamo=?", String.class, prestamo))
            .isEqualTo("DEVUELTO");
        comprobarNotificacion(lector, "PRESTAMO_DEVUELTO", prestamo);
    }

    @Test
    void b12ConservaSolicitudAprobacionCancelacionVencimientoYNotificaciones() throws Exception {
        long solicitud = solicitar(otroLector);
        assertThat(estadoReserva(solicitud)).isEqualTo("PENDIENTE");
        assertThat(ejemplarReserva(solicitud)).isNull();
        comprobarNotificacion(otroLector, "RESERVA_PENDIENTE", solicitud);

        assertThat(peticion("PUT", ruta(solicitud) + "/aprobar", bibliotecario, null).statusCode()).isEqualTo(200);
        assertThat(ejemplarReserva(solicitud)).isEqualTo(alternativa);
        assertThat(estadoEjemplar(alternativa)).isEqualTo("RESERVADO");
        assertThat(jdbc.queryForObject("""
            SELECT TIMESTAMPDIFF(HOUR,fecha_aprobacion,fecha_vencimiento) FROM reserva WHERE id_reserva=?
            """, Integer.class, solicitud)).isEqualTo(48);
        comprobarNotificacion(otroLector, "RESERVA_APROBADA", solicitud);

        assertThat(peticion("PUT", ruta(solicitud) + "/cancelar", otroLector, null).statusCode()).isEqualTo(200);
        assertThat(estadoReserva(solicitud)).isEqualTo("CANCELADA");
        assertThat(estadoEjemplar(alternativa)).isEqualTo("DISPONIBLE");
        comprobarNotificacion(otroLector, "RESERVA_CANCELADA", solicitud);

        long vencida = solicitar(otroLector);
        assertThat(peticion("PUT", ruta(vencida) + "/aprobar", bibliotecario, null).statusCode()).isEqualTo(200);
        jdbc.update("UPDATE reserva SET fecha_vencimiento=? WHERE id_reserva=?",
            LocalDateTime.now().minusMinutes(1), vencida);
        reservaService.vencerReservas();
        assertThat(estadoReserva(vencida)).isEqualTo("VENCIDA");
        assertThat(estadoEjemplar(alternativa)).isEqualTo("DISPONIBLE");
        comprobarNotificacion(otroLector, "RESERVA_VENCIDA", vencida);

        assertThat(retirar(reserva, alternativa).statusCode()).isEqualTo(200);
        comprobarNotificacion(lector, "RESERVA_RETIRADA", reserva);
        comprobarNotificacion(lector, "PRESTAMO_ACTIVO", idPrestamo(reserva));
        assertThat(cantidad("SELECT COUNT(*) FROM notificacion WHERE id_usuario=?", lector)).isEqualTo(2);
    }

    @Test
    void b13ClienteAnteriorConservaElOriginalYLasValidaciones() throws Exception {
        assertThat(peticion("PUT", ruta(reserva) + "/retirar", bibliotecario, "{\"diasPrestamo\":31}").statusCode())
            .isEqualTo(400);
        comprobarSinRetiro(reserva, original);
        assertThat(peticion("PUT", ruta(reserva) + "/retirar", bibliotecario, "{\"diasPrestamo\":7}").statusCode())
            .isEqualTo(200);
        comprobarRetiro(reserva, original);
        assertThat(peticion("PUT", ruta(reserva) + "/retirar", bibliotecario, "{\"diasPrestamo\":7}").statusCode())
            .isEqualTo(409);
    }

    @Test
    void ofreceAlternativasSiElOriginalYaNoEsAptoYNoLiberaUnaCopiaAjena() throws Exception {
        long otraReserva = insertarReserva(otroLector, original);
        JsonNode disponibles = json.readTree(opciones(reserva, bibliotecario).body());
        assertThat(disponibles.size()).isEqualTo(1);
        assertThat(disponibles.get(0).path("idEjemplar").asLong()).isEqualTo(alternativa);
        assertThat(disponibles.get(0).path("original").asBoolean()).isFalse();
        assertThat(retirar(reserva, original).statusCode()).isEqualTo(409);
        assertThat(retirar(reserva, alternativa).statusCode()).isEqualTo(200);
        comprobarRetiro(reserva, alternativa);
        comprobarSinRetiro(otraReserva, original);
    }

    @ParameterizedTest(name = "alternativo={0}, desactivación por API={1}")
    @CsvSource({"false,true", "true,true", "false,false", "true,false"})
    void rechazaUnRetiroEnEsperaSiDesactivanElLibro(boolean elegirAlternativa, boolean porApi) throws Exception {
        long elegido = elegirAlternativa ? alternativa : original;
        try (var conexion = dataSource.getConnection();
             var bloqueo = conexion.prepareStatement("SELECT id_ejemplar FROM ejemplar WHERE id_ejemplar=? FOR UPDATE")) {
            conexion.setAutoCommit(false);
            bloqueo.setLong(1, original);
            bloqueo.executeQuery().close();
            var retiro = http.sendAsync(solicitud("PUT", ruta(reserva) + "/retirar", bibliotecario, datosRetiro(elegido)),
                HttpResponse.BodyHandlers.ofString());
            try {
                esperarBloqueos(1);
                if (porApi) {
                    assertThat(http.send(solicitudDesactivarLibro(), HttpResponse.BodyHandlers.ofString())
                        .statusCode()).isEqualTo(200);
                } else {
                    assertThat(jdbc.update("UPDATE libro SET activo=false WHERE id_libro=?", libro)).isEqualTo(1);
                }
                assertThat(jdbc.queryForObject("SELECT activo FROM libro WHERE id_libro=?", Boolean.class, libro)).isFalse();
            } finally {
                conexion.rollback();
            }
            assertThat(retiro.get(10, TimeUnit.SECONDS).statusCode()).isEqualTo(409);
        }
        comprobarSinRetiro(reserva, original);
        assertThat(estadoEjemplar(alternativa)).isEqualTo("DISPONIBLE");
        assertThat(cantidad("SELECT COUNT(*) FROM prestamo WHERE id_usuario=?", lector)).isZero();
        assertThat(cantidad("SELECT COUNT(*) FROM notificacion WHERE id_usuario=?", lector)).isZero();
    }

    @ParameterizedTest(name = "alternativo={0}")
    @ValueSource(booleans = {false, true})
    void laDesactivacionEsperaSiElRetiroYaBloqueoElLibro(boolean elegirAlternativa) throws Exception {
        long elegido = elegirAlternativa ? alternativa : original;
        var antesDeConfirmar = new CountDownLatch(1);
        var permitirConfirmar = new CountDownLatch(1);
        doAnswer(invocacion -> {
            antesDeConfirmar.countDown();
            assertThat(permitirConfirmar.await(10, TimeUnit.SECONDS)).isTrue();
            return invocacion.callRealMethod();
        }).when(notificaciones).generar(eq(lector), anyString(), anyString(),
            eq("RESERVA_RETIRADA"), eq("RESERVA"), eq(reserva), anyString());

        var retiro = http.sendAsync(solicitud("PUT", ruta(reserva) + "/retirar", bibliotecario, datosRetiro(elegido)),
            HttpResponse.BodyHandlers.ofString());
        try {
            assertThat(antesDeConfirmar.await(10, TimeUnit.SECONDS)).isTrue();
            var desactivacion = http.sendAsync(solicitudDesactivarLibro(), HttpResponse.BodyHandlers.ofString());
            esperarBloqueos(1);
            assertThat(desactivacion.isDone()).isFalse();
            assertThat(jdbc.queryForObject("SELECT activo FROM libro WHERE id_libro=?", Boolean.class, libro)).isTrue();

            permitirConfirmar.countDown();
            assertThat(retiro.get(10, TimeUnit.SECONDS).statusCode()).isEqualTo(200);
            assertThat(desactivacion.get(10, TimeUnit.SECONDS).statusCode()).isEqualTo(200);
        } finally {
            permitirConfirmar.countDown();
        }
        comprobarRetiro(reserva, elegido);
        assertThat(jdbc.queryForObject("SELECT activo FROM libro WHERE id_libro=?", Boolean.class, libro)).isFalse();
    }

    private HttpRequest solicitudDesactivarLibro() {
        long categoria = jdbc.queryForObject("SELECT id_categoria FROM libro WHERE id_libro=?", Long.class, libro);
        String datos = """
            {"titulo":"Libro F10","activo":false,"categoria":{"idCategoria":%d},"autores":[]}
            """.formatted(categoria);
        return solicitud("PUT", "/api/libros/" + libro, bibliotecario, datos);
    }

    private boolean comprobarCarrera(long primera, long segunda, long copia) throws Exception {
        // Ambas peticiones quedan en espera en InnoDB antes de liberar la copia.
        try (var conexion = dataSource.getConnection();
             var bloqueo = conexion.prepareStatement("SELECT id_ejemplar FROM ejemplar WHERE id_ejemplar=? FOR UPDATE")) {
            conexion.setAutoCommit(false);
            bloqueo.setLong(1, copia);
            bloqueo.executeQuery().close();
            var una = http.sendAsync(solicitud("PUT", ruta(primera) + "/retirar", bibliotecario, datosRetiro(copia)),
                HttpResponse.BodyHandlers.ofString());
            var otra = http.sendAsync(solicitud("PUT", ruta(segunda) + "/retirar", bibliotecario, datosRetiro(copia)),
                HttpResponse.BodyHandlers.ofString());
            try {
                esperarBloqueos(2);
            } finally {
                conexion.rollback();
            }
            int primerEstado = una.get(10, TimeUnit.SECONDS).statusCode();
            int segundoEstado = otra.get(10, TimeUnit.SECONDS).statusCode();
            assertThat(List.of(primerEstado, segundoEstado)).containsExactlyInAnyOrder(200, 409);
            assertThat(cantidad("SELECT COUNT(*) FROM prestamo WHERE id_ejemplar=?", copia)).isEqualTo(1);
            return primerEstado == 200;
        }
    }

    private void esperarBloqueos(int minimo) throws InterruptedException {
        long limite = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
        while (esperasInnoDb() < minimo && System.nanoTime() < limite) {
            Thread.sleep(25);
        }
        assertThat(esperasInnoDb()).isGreaterThanOrEqualTo(minimo);
    }

    private int esperasInnoDb() {
        return jdbc.queryForObject("""
            SELECT COUNT(*) FROM performance_schema.data_lock_waits w
            JOIN performance_schema.data_locks l ON l.ENGINE_LOCK_ID=w.REQUESTING_ENGINE_LOCK_ID
            WHERE l.OBJECT_SCHEMA=DATABASE() AND l.OBJECT_NAME IN ('reserva','ejemplar','libro')
            """, Integer.class);
    }

    private long solicitar(long usuario) throws Exception {
        var respuesta = peticion("POST", "/api/reservas/solicitar", usuario, "{\"idLibro\":" + libro + "}");
        assertThat(respuesta.statusCode()).isEqualTo(201);
        return json.readTree(respuesta.body()).path("idReserva").asLong();
    }

    private long insertarLibro(long categoria) {
        long id = IDS.incrementAndGet();
        jdbc.update("INSERT INTO libro (id_libro,titulo,id_categoria) VALUES (?,?,?)", id, "Libro F10", categoria);
        return id;
    }

    private long insertarUsuario(String rol, String clave) {
        long id = IDS.incrementAndGet();
        jdbc.update("""
            INSERT INTO usuario (id_usuario,nombre,apellido,email,password,rol) VALUES (?,?,?,?,?,?)
            """, id, "Prueba", "F10", email(id), clave, rol);
        return id;
    }

    private long insertarEjemplar(long libro, String estado, boolean activo) {
        long id = IDS.incrementAndGet();
        jdbc.update("""
            INSERT INTO ejemplar (id_ejemplar,id_libro,codigo_inventario,estado,activo) VALUES (?,?,?,?,?)
            """, id, libro, "F10-" + id, estado, activo);
        return id;
    }

    private long insertarReserva(long usuario, long ejemplar) {
        long id = IDS.incrementAndGet();
        jdbc.update("""
            INSERT INTO reserva (id_reserva,id_usuario,id_libro,id_ejemplar,estado,fecha_vencimiento)
            VALUES (?,?,?,?,'APROBADA',?)
            """, id, usuario, libro, ejemplar, LocalDateTime.now().plusDays(1));
        return id;
    }

    private void comprobarSinRetiro(long id, long ejemplar) {
        assertThat(estadoReserva(id)).isEqualTo("APROBADA");
        assertThat(ejemplarReserva(id)).isEqualTo(ejemplar);
        assertThat(idPrestamo(id)).isNull();
        assertThat(estadoEjemplar(ejemplar)).isEqualTo("RESERVADO");
        assertThat(cantidad("SELECT COUNT(*) FROM prestamo WHERE id_ejemplar=?", ejemplar)).isZero();
    }

    private void comprobarRetiro(long id, long ejemplar) {
        assertThat(estadoReserva(id)).isEqualTo("RETIRADA");
        assertThat(ejemplarReserva(id)).isEqualTo(ejemplar);
        assertThat(estadoEjemplar(ejemplar)).isEqualTo("PRESTADO");
        assertThat(jdbc.queryForObject("""
            SELECT p.id_ejemplar FROM prestamo p JOIN reserva r ON r.id_prestamo=p.id_prestamo
            WHERE r.id_reserva=? AND p.id_usuario=r.id_usuario AND p.estado='ACTIVO'
            AND p.fecha_devolucion_prevista=DATE_ADD(p.fecha_prestamo, INTERVAL 7 DAY)
            """, Long.class, id)).isEqualTo(ejemplar);
        assertThat(jdbc.queryForObject("SELECT fecha_prestamo FROM prestamo WHERE id_prestamo=?",
            LocalDate.class, idPrestamo(id))).isEqualTo(LocalDate.now());
    }

    private String estadoReserva(long id) {
        return jdbc.queryForObject("SELECT estado FROM reserva WHERE id_reserva=?", String.class, id);
    }

    private String estadoEjemplar(long id) {
        return jdbc.queryForObject("SELECT estado FROM ejemplar WHERE id_ejemplar=?", String.class, id);
    }

    private Long ejemplarReserva(long id) {
        return jdbc.queryForObject("SELECT id_ejemplar FROM reserva WHERE id_reserva=?", Long.class, id);
    }

    private Long idPrestamo(long id) {
        return jdbc.queryForObject("SELECT id_prestamo FROM reserva WHERE id_reserva=?", Long.class, id);
    }

    private int cantidad(String consulta, long id) {
        return jdbc.queryForObject(consulta, Integer.class, id);
    }

    private void comprobarNotificacion(long usuario, String tipo, long referencia) {
        assertThat(jdbc.queryForObject("""
            SELECT COUNT(*) FROM notificacion WHERE id_usuario=? AND tipo=? AND id_referencia=?
            """, Integer.class, usuario, tipo, referencia)).isEqualTo(1);
    }

    private HttpResponse<String> opciones(long id, long usuario) throws IOException, InterruptedException {
        return peticion("GET", ruta(id) + "/ejemplares-retiro", usuario, null);
    }

    private HttpResponse<String> retirar(long id, long ejemplar) throws IOException, InterruptedException {
        return peticion("PUT", ruta(id) + "/retirar", bibliotecario, datosRetiro(ejemplar));
    }

    private HttpResponse<String> peticion(String metodo, String ruta, long usuario, String cuerpo)
            throws IOException, InterruptedException {
        return http.send(solicitud(metodo, ruta, usuario, cuerpo), HttpResponse.BodyHandlers.ofString());
    }

    private HttpRequest solicitud(String metodo, String ruta, long usuario, String cuerpo) {
        var builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + puerto + ruta))
            .timeout(Duration.ofSeconds(25));
        if (usuario != 0) {
            String credenciales = email(usuario) + ":" + CLAVE_FICTICIA;
            builder.header("Authorization",
                "Basic " + Base64.getEncoder().encodeToString(credenciales.getBytes(StandardCharsets.UTF_8)));
        }
        if (cuerpo != null) {
            builder.header("Content-Type", "application/json");
        }
        return builder.method(metodo, cuerpo == null ? HttpRequest.BodyPublishers.noBody()
            : HttpRequest.BodyPublishers.ofString(cuerpo)).build();
    }

    private static String ruta(long id) {
        return "/api/reservas/" + id;
    }

    private static String email(long id) {
        return "f10-" + id + "@example.test";
    }

    private static String datosRetiro(long ejemplar) {
        return "{\"diasPrestamo\":7,\"idEjemplar\":" + ejemplar + "}";
    }
}
