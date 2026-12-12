package com.alejandro.mtogateway;

import com.alejandro.mtogateway.controller.FallbackController;
import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.cloud.gateway.server.mvc.common.MvcUtils;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.web.client.ResourceAccessException;

import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.ConnectException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ProtocolException;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.net.UnknownHostException;
import java.net.http.HttpClient;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.TimeoutException;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.net.ssl.SSLHandshakeException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Qué ve el cliente cuando el servicio de destino no está.
 *
 * <p>Va en su propio contexto porque necesita justo lo contrario que
 * {@link GatewayRoutingIntegrationTest}: un destino que no responde. Sin el filtro
 * {@code CircuitBreaker} y su fallback, esto sería un 500 con la traza del proxy dentro, y el
 * cliente no podría distinguir «he pedido algo mal» de «mto-stock está caído».</p>
 */
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        // 45s y no los 30s de produccion a proposito: el Retry-After se lee de la configuracion
        // real del circuito, asi que con un valor distinto del de application.yaml el test no puede
        // pasar por casualidad si alguien vuelve a escribir la cifra a mano.
        properties = {
                "resilience4j.circuitbreaker.configs.default.wait-duration-in-open-state=45s",
                // El plazo de respuesta, corto: mto-maintenance es aqui un servicio que acepta la conexion
                // y no contesta nunca. Los demas apuntan a un puerto cerrado, que falla al instante.
                "spring.http.clients.read-timeout=400ms"})
class GatewayFallbackIntegrationTest {

    private static final HttpClient CLIENT = HttpClient.newBuilder()
            .proxy(HttpClient.Builder.NO_PROXY)
            .build();

    /** Un puerto que se reserva y se suelta acto seguido: nadie escucha ahí. */
    private static int closedPort() {
        try (ServerSocket socket = new ServerSocket()) {
            socket.bind(new InetSocketAddress("127.0.0.1", 0));
            return socket.getLocalPort();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /**
     * Un servicio mudo: el sistema completa la conexión (la cola de {@code accept}) y nadie lee ni
     * contesta. Es lo que ve el gateway de un servicio que recibe la petición y tarda más que el
     * timeout.
     */
    private static ServerSocket muteService;

    /** Lee la petición entera y cierra sin contestar: pudo hacer la operación antes de cortar. */
    private static ServerSocket closingService;

    /** Lo mismo, pero cortando con un RST («Connection reset»). */
    private static ServerSocket resettingService;

    @AfterAll
    static void closeTheMuteService() throws IOException {
        for (ServerSocket service : java.util.Arrays.asList(muteService, closingService, resettingService)) {
            if (service != null) {
                service.close();
            }
        }
    }

    /** Un servicio que lee cada petición hasta el final de su cuerpo y corta sin escribir nada. */
    private static ServerSocket readsAndHangsUp(boolean reset) throws IOException {
        ServerSocket server = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
        Thread.ofVirtual().start(() -> {
            while (!server.isClosed()) {
                try (Socket socket = server.accept()) {
                    readWholeRequest(socket.getInputStream());
                    if (reset) {
                        socket.setSoLinger(true, 0);
                    }
                } catch (IOException e) {
                    // cerrado al acabar la clase, o un cliente que se fue: nada que hacer
                }
            }
        });
        return server;
    }

    private static void readWholeRequest(InputStream in) throws IOException {
        StringBuilder head = new StringBuilder();
        while (!head.toString().endsWith("\r\n\r\n")) {
            int read = in.read();
            if (read < 0) {
                return;
            }
            head.append((char) read);
        }
        Matcher length = Pattern.compile("(?i)content-length: *(\\d+)").matcher(head);
        if (length.find()) {
            in.readNBytes(Integer.parseInt(length.group(1)));
        }
    }

    @DynamicPropertySource
    static void pointStockAtNothing(DynamicPropertyRegistry registry) throws IOException {
        String dead = "http://127.0.0.1:" + closedPort();
        muteService = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
        String mute = "http://127.0.0.1:" + muteService.getLocalPort();
        registry.add("app.services.stock.url", () -> dead);
        registry.add("app.services.maintenance.url", () -> mute);
        registry.add("app.services.configuration.url", () -> dead);
        closingService = readsAndHangsUp(false);
        resettingService = readsAndHangsUp(true);
        registry.add("app.services.users.url", () -> "http://127.0.0.1:" + closingService.getLocalPort());
        registry.add("app.services.notification.url", () -> "http://127.0.0.1:" + resettingService.getLocalPort());
        registry.add("app.services.resources.url", () -> dead);
        registry.add("app.services.production.url", () -> dead);
    }

    @MockitoBean
    private JwtDecoder jwtDecoder;

    @Autowired
    private CircuitBreakerRegistry circuitBreakerRegistry;

    @Autowired
    private FallbackController fallbackController;

    @LocalServerPort
    private int gatewayPort;

    @BeforeEach
    void stubTheToken() {
        Jwt jwt = Jwt.withTokenValue("stub-token")
                .header("alg", "RS256")
                .claim("preferred_username", "tester")
                .issuedAt(Instant.now())
                .expiresAt(Instant.now().plusSeconds(300))
                .build();
        org.mockito.Mockito.when(jwtDecoder.decode(org.mockito.ArgumentMatchers.anyString())).thenReturn(jwt);
    }

    @Test
    void anUnreachableServiceBecomesA503AndNotA500() throws Exception {
        HttpResponse<String> response = call("/api/stock/materials");

        assertEquals(503, response.statusCode());
        assertEquals("45", response.headers().firstValue("Retry-After").orElse(null),
                "Derivado de wait-duration-in-open-state, no escrito a mano: reintentar antes de que "
                        + "el circuito se plantee cerrarse solo suma peticiones rechazadas");
    }

    @Test
    void theFallbackBodySaysWhichServiceIsDownAndCarriesTheCorrelationId() throws Exception {
        HttpResponse<String> response = call("/api/stock/materials");

        assertTrue(response.headers().firstValue("Content-Type").orElse("")
                .startsWith("application/problem+json"));
        assertTrue(response.body().contains("mto-stock"), "El cuerpo nombra el servicio, no la ruta interna");

        String correlationId = response.headers().firstValue("X-Correlation-Id").orElseThrow();
        assertTrue(response.body().contains(correlationId));
    }

    /**
     * El servicio recibió la petición y no contestó dentro del {@code read-timeout}: pudo hacer lo que
     * se le pedía. Eso no es el 503 «reintenta» de un servicio caído, sino un 504 sin
     * {@code Retry-After} que dice que no se sabe, con el mismo cuerpo (servicio, correlación, ruta).
     */
    @Test
    void aServiceThatGotTheRequestAndDidNotAnswerInTimeIsA504WithoutRetryAfter() throws Exception {
        HttpResponse<String> response = CLIENT.send(
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + gatewayPort + "/api/maintenance/orders"))
                        .header("Authorization", "Bearer stub-token")
                        .POST(HttpRequest.BodyPublishers.ofString("{}"))
                        .build(),
                HttpResponse.BodyHandlers.ofString());

        assertEquals(504, response.statusCode(), response.body());
        assertTrue(response.headers().firstValue("Retry-After").isEmpty(),
                "Un Retry-After invita a repetir una operación que quizá ya se hizo");
        assertTrue(response.headers().firstValue("Content-Type").orElse("").startsWith("application/problem+json"));
        assertTrue(response.body().contains("\"service\":\"mto-maintenance\""), response.body());
        assertTrue(response.body().contains("\"status\":504"), response.body());
        assertTrue(response.body().contains("No se sabe si la operación se hizo"), response.body());
        assertTrue(response.body().contains("/api/maintenance/orders"), response.body());
        assertTrue(response.body().contains(response.headers().firstValue("X-Correlation-Id").orElseThrow()));
    }

    /**
     * El servicio leyó el {@code POST} entero y cerró sin contestar: pudo hacer commit antes de caer.
     * No es el 503 «reintenta»: es un 502 sin {@code Retry-After} que dice que no se sabe.
     */
    @Test
    void aServiceThatReadTheRequestAndHungUpIsA502WithoutRetryAfter() throws Exception {
        HttpResponse<String> response = post("/api/users/users");

        assertEquals(502, response.statusCode(), response.body());
        assertTrue(response.headers().firstValue("Retry-After").isEmpty(),
                "Un Retry-After invita a repetir una operación que quizá ya se hizo");
        assertTrue(response.headers().firstValue("Content-Type").orElse("").startsWith("application/problem+json"));
        assertTrue(response.body().contains("\"service\":\"mto-users\""), response.body());
        assertTrue(response.body().contains("\"status\":502"), response.body());
        assertTrue(response.body().contains("No se sabe si la operación se hizo"), response.body());
        assertTrue(response.body().contains(response.headers().firstValue("X-Correlation-Id").orElseThrow()));
    }

    /** Lo mismo cuando corta con un reset. */
    @Test
    void aServiceThatReadTheRequestAndResetTheConnectionIsA502WithoutRetryAfter() throws Exception {
        HttpResponse<String> response = post("/api/notifications/admin/broadcasts");

        assertEquals(502, response.statusCode(), response.body());
        assertTrue(response.headers().firstValue("Retry-After").isEmpty());
        assertTrue(response.body().contains("\"service\":\"mto-notification\""), response.body());
        assertTrue(response.body().contains("No se sabe si la operación se hizo"), response.body());
    }

    private HttpResponse<String> post(String path) throws Exception {
        return CLIENT.send(
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + gatewayPort + path))
                        .header("Authorization", "Bearer stub-token")
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString("{\"a\":1}"))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
    }

    /** Con el circuito abierto no se llama al servicio: nada se hizo, y el 503 dice cuándo volver. */
    @Test
    void anOpenCircuitIsStillA503WithRetryAfter() throws Exception {
        CircuitBreaker circuit = circuitBreakerRegistry.circuitBreaker("mtoMaintenance");
        circuit.transitionToOpenState();
        try {
            HttpResponse<String> response = call("/api/maintenance/orders");

            assertEquals(503, response.statusCode(), response.body());
            assertEquals("45", response.headers().firstValue("Retry-After").orElse(null));
            assertTrue(response.body().contains("mto-maintenance"));
        } finally {
            circuit.reset();
        }
    }

    /**
     * Lo que el filtro del circuito deja apuntado, caso a caso: solo lo que se sabe que no salió es
     * un 503 con {@code Retry-After}; un timeout con la petición ya enviada es un 504, y cualquier
     * otro fallo, un 502. Un timeout de <i>conexión</i> es también un {@code HttpTimeoutException}, y
     * no salió nada.
     */
    @Test
    void onlyWhatIsKnownNotToHaveBeenSentIsA503() {
        assertEquals(504, statusFor(new TimeoutException("TimeLimiter 'mtoStock' recorded a timeout exception.")));
        assertEquals(504, statusFor(new ResourceAccessException("I/O error",
                new HttpTimeoutException("Request timed out"))));
        assertEquals(504, statusFor(new RuntimeException(new SocketTimeoutException("Read timed out"))));

        assertEquals(503, statusFor(new ResourceAccessException("I/O error",
                new HttpConnectTimeoutException("HTTP connect timed out"))));
        assertEquals(503, statusFor(new ResourceAccessException("I/O error", new ConnectException())));
        assertEquals(503, statusFor(CallNotPermittedException.createCallNotPermittedException(
                circuitBreakerRegistry.circuitBreaker("mtoStock"))));
        assertEquals(503, statusFor(new ResourceAccessException("I/O error",
                new IOException(new UnknownHostException("mto-stock")))));
        assertEquals(503, statusFor(new ResourceAccessException("I/O error",
                new SSLHandshakeException("no hay certificado de confianza"))));

        assertEquals(502, statusFor(new ResourceAccessException("I/O error",
                new IOException("HTTP/1.1 header parser received no bytes", new EOFException()))));
        assertEquals(502, statusFor(new ResourceAccessException("I/O error",
                new SocketException("Connection reset"))));
        assertEquals(502, statusFor(new ResourceAccessException("I/O error",
                new ProtocolException("Invalid status line"))));
        assertEquals(502, statusFor(new IllegalStateException("otra cosa")));
        assertEquals(502, statusFor(null));
    }

    private int statusFor(Throwable failure) {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/fallback/stock");
        if (failure != null) {
            request.setAttribute(MvcUtils.CIRCUITBREAKER_EXECUTION_EXCEPTION_ATTR, failure);
        }
        ResponseEntity<ProblemDetail> response = fallbackController.fallback("stock", request);
        assertEquals(response.getStatusCode().value() == 503, response.getHeaders().containsHeader("Retry-After"));
        return response.getStatusCode().value();
    }

    /**
     * Para un navegador en otro origen, un {@code Retry-After} sin exponer llega y no se puede leer
     * desde JavaScript. El 503 lo contesta el propio gateway (un {@code forward}, no el proxy), así
     * que lleva un solo {@code Access-Control-Allow-Origin}: el suyo.
     */
    @Test
    void aBrowserOnAnotherOriginCanReadTheRetryAfterOfThe503() throws Exception {
        HttpResponse<String> response = CLIENT.send(
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + gatewayPort + "/api/stock/materials"))
                        .header("Authorization", "Bearer stub-token")
                        .header("Origin", "http://localhost:4200")
                        .build(),
                HttpResponse.BodyHandlers.ofString());

        assertEquals(503, response.statusCode());
        assertEquals(List.of("http://localhost:4200"), response.headers().allValues("Access-Control-Allow-Origin"));
        String exposed = String.join(",", response.headers().allValues("Access-Control-Expose-Headers"));
        assertTrue(exposed.contains("Retry-After"), "Expuestas: " + exposed);
    }

    /**
     * Tras el {@code forward} interno, {@code getRequestURI()} sería {@code /fallback/stock}. Lo que
     * le sirve al cliente es la ruta que él pidió.
     */
    @Test
    void theFallbackReportsThePathTheClientActuallyAskedFor() throws Exception {
        HttpResponse<String> response = call("/api/stock/materials");

        assertTrue(response.body().contains("/api/stock/materials"),
                "En 'instance' va la ruta pública, no /fallback/stock. Cuerpo: " + response.body());
    }

    @Test
    void eachServiceGetsItsOwnFallback() throws Exception {
        assertTrue(call("/api/configuration/profiles").body().contains("mto-configuration"));
        assertTrue(call("/api/users/profiles").body().contains("mto-users"));
        assertTrue(call("/api/notifications/inbox").body().contains("mto-notification"));
        assertTrue(call("/api/resources/vehicles").body().contains("mto-resources"));
        assertTrue(call("/api/production/progress").body().contains("mto-production"));
    }

    /**
     * Las rutas de Actuator no llevan circuit breaker a propósito, así que un servicio caído sale
     * por el despacho de error. Ese despacho pasa por la cadena de seguridad, y sin permitir
     * {@code /error} el cliente recibía un <b>401</b>: «tu token no vale» cuando el problema real
     * era que el servicio no respondía.
     */
    @Test
    void anErrorOnARouteWithoutACircuitBreakerIsNotDisguisedAsA401() throws Exception {
        HttpResponse<String> response = CLIENT.send(
                HttpRequest.newBuilder(URI.create(
                        "http://127.0.0.1:" + gatewayPort + "/api/stock/actuator/health")).build(),
                HttpResponse.BodyHandlers.ofString());

        assertEquals(500, response.statusCode(),
                "El error que se ve tiene que ser el que ha pasado, no uno de autenticación");
    }

    private HttpResponse<String> call(String path) throws Exception {
        return CLIENT.send(
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + gatewayPort + path))
                        .header("Authorization", "Bearer stub-token")
                        .build(),
                HttpResponse.BodyHandlers.ofString());
    }
}
