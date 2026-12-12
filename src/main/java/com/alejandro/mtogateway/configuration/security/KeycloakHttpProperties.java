package com.alejandro.mtogateway.configuration.security;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.time.Duration;

/**
 * Los plazos de la llamada a Keycloak que Spring Security hace por su cuenta ({@code
 * app.keycloak.http.*}) y que, sin esto, no tenía uno razonable: descargar el JWK Set con el que se
 * validan los JWT (30 s de conexión y 30 s de lectura: una petición con un token que obliga a
 * descargarlo esperaba a un Keycloak mudo mucho más que los 15 s que el propio gateway da a un
 * servicio). Los mismos nombres que en los servicios; aquí no hay plazos de token porque el gateway
 * no pide ninguno: no tiene cuenta de servicio.
 *
 * @param jwkSetConnectTimeout conectar con el JWK Set
 * @param jwkSetReadTimeout    cada lectura de la respuesta del JWK Set
 */
@ConfigurationProperties(prefix = "app.keycloak.http")
public record KeycloakHttpProperties(@DefaultValue("2s") Duration jwkSetConnectTimeout,
                                     @DefaultValue("3s") Duration jwkSetReadTimeout) {

    public KeycloakHttpProperties {
        requirePositive(jwkSetConnectTimeout, "app.keycloak.http.jwk-set-connect-timeout");
        requirePositive(jwkSetReadTimeout, "app.keycloak.http.jwk-set-read-timeout");
    }

    /** Un plazo a cero o negativo es, para el cliente HTTP, no tener plazo: mejor no arrancar. */
    private static void requirePositive(Duration value, String property) {
        if (value == null || value.isZero() || value.isNegative()) {
            throw new IllegalArgumentException(property + " must be a positive duration");
        }
    }
}
