package com.alejandro.mtogateway;

import com.alejandro.mtogateway.configuration.security.KeycloakHttpProperties;
import com.alejandro.mtogateway.configuration.security.SecurityConfiguration;
import com.alejandro.mtogateway.configuration.security.SecurityProperties;
import com.alejandro.mtogateway.filter.CorrelationIdFilter;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.security.oauth2.server.resource.autoconfigure.OAuth2ResourceServerProperties;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.micrometer.metrics.autoconfigure.export.prometheus.PrometheusScrapeEndpoint;
import org.springframework.boot.micrometer.metrics.test.autoconfigure.AutoConfigureMetrics;
import org.springframework.cloud.circuitbreaker.resilience4j.Resilience4JCircuitBreakerFactory;
import org.springframework.cloud.gateway.server.mvc.config.GatewayMvcProperties;
import org.springframework.cloud.gateway.server.mvc.config.RouteProperties;
import org.springframework.context.ApplicationContext;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtException;
import org.springframework.security.web.SecurityFilterChain;

import javax.sql.DataSource;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

@SpringBootTest
// Boot apaga la exportacion de metricas en los tests salvo que se pida: sin esto, el endpoint de
// Prometheus no se registra en el contexto y la comprobacion de abajo fallaria por una razon que no
// tiene nada que ver con la configuracion del gateway.
@AutoConfigureMetrics
class MtoGatewayApplicationTests {

    @Autowired
    private ApplicationContext context;

    @Autowired
    private GatewayMvcProperties gatewayProperties;

    @Test
    void contextLoads() {
        assertNotNull(context.getBean(CorrelationIdFilter.class));
    }

    /**
     * El circuito de las rutas de la API llama al servicio en un hilo virtual: la configuración que
     * cambia su executor llega de verdad a la fábrica que usan las rutas. Sin ella, cada llamada
     * proxificada esperaría en un hilo de plataforma aunque los hilos virtuales estén activos.
     */
    @Test
    void theCircuitBreakerOfTheRoutesCallsOnAVirtualThread() {
        Thread thread = context.getBean(Resilience4JCircuitBreakerFactory.class).create("mtoStock").run(Thread::currentThread);

        assertTrue(thread.isVirtual(), thread.getName());
        assertTrue(thread.getName().startsWith("circuit-breaker-"), thread.getName());
    }

    /**
     * Un Keycloak que acepta la conexión y no sirve el JWK Set: el decodificador por defecto esperaba
     * 30 s de lectura, el doble de lo que el gateway espera a un servicio. Con
     * {@code app.keycloak.http.jwk-set-read-timeout} el token se rechaza dentro de ese plazo.
     */
    @Test
    void aJwkSetThatNeverAnswersRejectsTheTokenWithinItsTimeoutInsteadOfWaitingThirtySeconds() throws Exception {
        try (ServerSocket mute = new ServerSocket(0, 50, InetAddress.getLoopbackAddress())) {
            OAuth2ResourceServerProperties resourceServer = new OAuth2ResourceServerProperties();
            resourceServer.getJwt().setIssuerUri("http://127.0.0.1:" + mute.getLocalPort() + "/realms/mto");
            Duration timeout = Duration.ofMillis(300);
            // Una instancia propia y no el bean: el bean es un proxy de @Configuration, y su metodo
            // @Bean devolveria el decodificador del contexto sin mirar estos argumentos.
            JwtDecoder decoder = new SecurityConfiguration(context.getBean(SecurityProperties.class), null, null)
                    .jwtDecoder(resourceServer, new KeycloakHttpProperties(timeout, timeout));
            Base64.Encoder base64 = Base64.getUrlEncoder().withoutPadding();
            String token = base64.encodeToString("{\"alg\":\"RS256\",\"typ\":\"JWT\",\"kid\":\"key-1\"}".getBytes(StandardCharsets.UTF_8))
                    + "." + base64.encodeToString("{\"sub\":\"subject-1\",\"exp\":4102444800}".getBytes(StandardCharsets.UTF_8))
                    + "." + base64.encodeToString(new byte[256]);

            assertTimeoutPreemptively(Duration.ofSeconds(5), () -> assertThrows(JwtException.class, () -> decoder.decode(token)),
                    "La descarga del JWK Set sigue esperando con los plazos por defecto");
        }
    }

    /** Los plazos que llegan al contexto son los de {@code application.yaml}, y uno a cero no arranca. */
    @Test
    void theJwkSetTimeoutsAreBoundAndOneThatIsNoneStopsTheStartup() {
        KeycloakHttpProperties properties = context.getBean(KeycloakHttpProperties.class);
        assertEquals(Duration.ofSeconds(2), properties.jwkSetConnectTimeout());
        assertEquals(Duration.ofSeconds(3), properties.jwkSetReadTimeout());

        assertThrows(IllegalArgumentException.class, () -> new KeycloakHttpProperties(Duration.ofSeconds(2), Duration.ZERO));
        assertThrows(IllegalArgumentException.class, () -> new KeycloakHttpProperties(null, Duration.ofSeconds(3)));
    }

    /**
     * La razón por la que este repositorio dejó de arrastrar {@code spring-boot-starter-data-jpa} y
     * {@code postgresql}: con ellos en el classpath, arrancar el gateway exigía un Postgres delante
     * para no persistir absolutamente nada. Si alguien vuelve a añadirlos por costumbre, este test
     * lo dice antes de que el gateway deje de arrancar en un entorno donde no hay base de datos.
     */
    @Test
    void theGatewayStartsWithoutADataSource() {
        assertEquals(0, context.getBeanNamesForType(DataSource.class).length);
    }

    /**
     * Comprobación barata que caza erratas en el YAML: los identificadores de las doce rutas y,
     * sobre todo, que las de Actuator tienen un {@code order} menor que las de la API. Que el orden
     * además funcione de verdad lo prueba {@code GatewayRoutingIntegrationTest} contra un servicio
     * real.
     */
    @Test
    void everyRouteIsBoundAndTheActuatorRoutesComeFirst() {
        List<RouteProperties> routes = gatewayProperties.getRoutes();

        assertEquals(
                List.of("mto-configuration-actuator", "mto-stock-actuator", "mto-maintenance-actuator", "mto-users-actuator",
                        "mto-notification-actuator", "mto-resources-actuator", "mto-production-actuator",
                        "mto-configuration-api", "mto-stock-api", "mto-maintenance-api", "mto-users-api", "mto-notification-api",
                        "mto-resources-api", "mto-production-api"),
                routes.stream().map(RouteProperties::getId).toList());

        int lastActuatorOrder = routes.subList(0, 7).stream().mapToInt(RouteProperties::getOrder).max().orElseThrow();
        int firstApiOrder = routes.subList(7, 14).stream().mapToInt(RouteProperties::getOrder).min().orElseThrow();
        assertTrue(lastActuatorOrder < firstApiOrder,
                "Las rutas de Actuator tienen que evaluarse antes que el comodín de la API");
    }

    /**
     * Las métricas se publican de verdad. El endpoint de Prometheus no lo trae Actuator por sí
     * solo: depende de que {@code micrometer-registry-prometheus} esté en el classpath, y esa
     * dependencia es de ámbito {@code runtime}, así que si alguien la quita nada deja de compilar y
     * el gateway simplemente desaparece del <i>scrape</i> sin avisar.
     */
    @Test
    void thePrometheusEndpointIsAvailable() {
        assertEquals(1, context.getBeanNamesForType(PrometheusScrapeEndpoint.class).length);
    }

    /**
     * Con {@code spring-boot-starter-security} en el classpath, quedarse sin
     * {@code SecurityFilterChain} propio devuelve el control a la cadena por defecto de Boot:
     * formulario de login, CSRF y sesiones delante de una API.
     */
    @Test
    void exactlyOneSecurityFilterChainIsPublished() {
        assertEquals(1, context.getBeanNamesForType(SecurityFilterChain.class).length);
    }
}
