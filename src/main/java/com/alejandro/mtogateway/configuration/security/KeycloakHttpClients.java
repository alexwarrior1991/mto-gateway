package com.alejandro.mtogateway.configuration.security;

import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.web.client.RestOperations;
import org.springframework.web.client.RestTemplate;

import java.time.Duration;

/**
 * El cliente HTTP con plazo de la llamada a Keycloak que hace Spring Security: el JWK Set (resource
 * server). Es el que Spring Security construye por defecto, más los plazos de {@link
 * KeycloakHttpProperties}.
 */
public final class KeycloakHttpClients {

    private KeycloakHttpClients() {
    }

    /**
     * El {@code RestOperations} del JWK Set para {@code NimbusJwtDecoder.withJwkSetUri(...).restOperations(...)}:
     * el mismo {@code RestTemplate} sobre {@code SimpleClientHttpRequestFactory} que usa el
     * decodificador por defecto ({@code RestTemplateWithDefaultTimeouts}), con estos plazos en vez
     * de sus 30 s y 30 s.
     */
    public static RestOperations jwkSetRestOperations(Duration connectTimeout, Duration readTimeout) {
        SimpleClientHttpRequestFactory requestFactory = new SimpleClientHttpRequestFactory();
        requestFactory.setConnectTimeout(connectTimeout);
        requestFactory.setReadTimeout(readTimeout);
        return new RestTemplate(requestFactory);
    }
}
