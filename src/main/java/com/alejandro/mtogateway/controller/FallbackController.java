package com.alejandro.mtogateway.controller;

import com.alejandro.mtogateway.filter.CorrelationIdFilter;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import jakarta.servlet.RequestDispatcher;
import jakarta.servlet.http.HttpServletRequest;
import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import org.slf4j.MDC;
import org.springframework.cloud.gateway.server.mvc.common.MvcUtils;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.net.ConnectException;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.net.UnknownHostException;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpTimeoutException;
import java.nio.channels.UnresolvedAddressException;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.TimeoutException;
import javax.net.ssl.SSLHandshakeException;

/**
 * Respuesta cuando el circuito de un servicio está abierto o la llamada ha fallado.
 *
 * <p>Sin esto, un servicio caído se traduce en un 500 con la traza del proxy dentro: el cliente no
 * sabe si el problema es suyo, del gateway o del servicio, y el 500 invita a reintentar justo
 * cuando menos conviene. Aquí sale un 503 con {@code Retry-After} y un cuerpo que dice qué servicio
 * concreto no está disponible.</p>
 *
 * <p>No todo fallo es el mismo. Solo si se sabe que la petición no llegó a salir (conexión rechazada,
 * circuito abierto) es ese 503: no se hizo nada y reintentar más tarde es seguro. Si salió y el
 * servicio no contestó a tiempo es un <b>504 sin {@code Retry-After}</b>, y si cortó la conexión sin
 * contestar (o falló de cualquier otra forma), un <b>502 sin {@code Retry-After}</b>: el servicio pudo
 * recibirla y hacerla, así que el gateway no sabe si la operación se hizo y no invita a repetirla.
 * Antes todos salían como 503 «reintenta», y un {@code POST} que tardaba más que el timeout, o cuya
 * respuesta se perdía, se repetía sobre uno que quizá ya había escrito.</p>
 *
 * <p>Se llega por un {@code forward} interno declarado en el {@code fallbackUri} de cada ruta, así
 * que la ruta pública que el cliente pidió no cambia: sigue siendo la suya en {@code instance}.</p>
 */
@RestController
public class FallbackController {

    /**
     * Lo que hay que saber de cada servicio para contestar por él: su nombre legible —para que el
     * cuerpo del error diga «mto-stock» y no el segmento de la URL— y el identificador de su
     * circuito, que es de donde se saca el {@code Retry-After}.
     *
     * <p>Es un único mapa a propósito: añadir un servicio ferroviario nuevo toca un solo sitio.
     * Uno que no esté aquí tampoco rompe nada — se usa el segmento de la URL como nombre y la
     * configuración por defecto del registro para la espera.</p>
     */
    private record DownstreamService(String displayName, String circuitBreakerId) {
    }

    private static final Map<String, DownstreamService> SERVICES = Map.of(
            "configuration", new DownstreamService("mto-configuration", "mtoConfiguration"),
            "stock", new DownstreamService("mto-stock", "mtoStock"),
            "maintenance", new DownstreamService("mto-maintenance", "mtoMaintenance"),
            "users", new DownstreamService("mto-users", "mtoUsers"),
            "notification", new DownstreamService("mto-notification", "mtoNotification"),
            "resources", new DownstreamService("mto-resources", "mtoResources"),
            "production", new DownstreamService("mto-production", "mtoProduction")
    );

    private final CircuitBreakerRegistry circuitBreakerRegistry;

    public FallbackController(CircuitBreakerRegistry circuitBreakerRegistry) {
        this.circuitBreakerRegistry = circuitBreakerRegistry;
    }

    @RequestMapping("/fallback/{service}")
    public ResponseEntity<ProblemDetail> fallback(@PathVariable String service, HttpServletRequest request) {
        DownstreamService downstream = SERVICES.get(service);
        String serviceName = (downstream != null) ? downstream.displayName() : service;

        Outcome outcome = outcomeOf(request.getAttribute(MvcUtils.CIRCUITBREAKER_EXECUTION_EXCEPTION_ATTR));

        ProblemDetail problemDetail = ProblemDetail.forStatusAndDetail(outcome.status, switch (outcome) {
            case NOT_SENT -> "El servicio " + serviceName + " no está disponible en este momento.";
            case TIMED_OUT -> "El servicio " + serviceName + " no ha contestado a tiempo." + OUTCOME_UNKNOWN;
            case BROKEN -> "La llamada al servicio " + serviceName + " ha fallado sin una respuesta válida." + OUTCOME_UNKNOWN;
        });
        problemDetail.setTitle(outcome.status.getReasonPhrase());
        problemDetail.setInstance(URI.create(originalPath(request)));
        problemDetail.setProperty("service", serviceName);

        String correlationId = MDC.get(CorrelationIdFilter.MDC_KEY);
        if (correlationId != null) {
            problemDetail.setProperty(CorrelationIdFilter.MDC_KEY, correlationId);
        }

        ResponseEntity.BodyBuilder response = ResponseEntity.status(outcome.status);
        if (outcome == Outcome.NOT_SENT) {
            // Solo cuando la peticion no llego a salir: ahi reintentar es seguro y se sabe cuando.
            response.header(HttpHeaders.RETRY_AFTER, String.valueOf(retryAfterSeconds(downstream)));
        }
        return response.contentType(MediaType.APPLICATION_PROBLEM_JSON).body(problemDetail);
    }

    private static final String OUTCOME_UNKNOWN =
            " No se sabe si la operación se hizo: compruébalo antes de repetirla.";

    /** Qué se sabe de la petición cuando la llamada al servicio ha fallado. */
    enum Outcome {
        /** No llegó a salir: no se hizo nada y reintentar más tarde es seguro. */
        NOT_SENT(HttpStatus.SERVICE_UNAVAILABLE),
        /** Salió y no hubo respuesta a tiempo. */
        TIMED_OUT(HttpStatus.GATEWAY_TIMEOUT),
        /** Cualquier otra cosa: salió, o no se sabe, y la respuesta no llegó entera. */
        BROKEN(HttpStatus.BAD_GATEWAY);

        final HttpStatus status;

        Outcome(HttpStatus status) {
            this.status = status;
        }
    }

    /**
     * Clasifica el fallo que trajo la petición hasta aquí. <b>Solo es un 503 «reintenta» lo que se
     * sabe que no salió</b>; de todo lo demás no se sabe si el servicio hizo la operación.
     *
     * <p>El filtro {@code CircuitBreaker} de Spring Cloud Gateway deja la excepción en el atributo
     * {@link MvcUtils#CIRCUITBREAKER_EXECUTION_EXCEPTION_ATTR} antes del {@code forward}. Lo que llega
     * (comprobado con la 5.0.3 y el cliente HTTP de la JDK):</p>
     * <ul>
     *   <li>circuito abierto: {@link CallNotPermittedException}; no se llamó al servicio;</li>
     *   <li>conexión rechazada ({@link ConnectException}), {@code connect-timeout}
     *       ({@link HttpConnectTimeoutException}), host que no resuelve ({@link UnknownHostException},
     *       {@link UnresolvedAddressException}) o TLS que no se llega a negociar
     *       ({@link SSLHandshakeException}), como causa de un {@code ResourceAccessException}: la
     *       petición no salió;</li>
     *   <li>{@code read-timeout}: un {@code ResourceAccessException} cuya causa es
     *       {@link HttpTimeoutException}; la petición salió entera y no hubo respuesta a tiempo;</li>
     *   <li>el {@code TimeLimiter} del circuito: {@link TimeoutException}; lo mismo, cortado por la red
     *       de seguridad;</li>
     *   <li>el servicio lee la petición y cierra o resetea sin contestar, o contesta algo que no es
     *       HTTP: un {@code IOException} ({@code EOFException}, «Connection reset»,
     *       {@code ProtocolException}...). Pudo hacer la operación antes de cortar.</li>
     * </ul>
     *
     * <p>Se recorre la cadena de causas entera buscando primero lo que dice que no salió:
     * {@code HttpConnectTimeoutException} es hija de {@code HttpTimeoutException} (no de
     * {@code ConnectException}), y un timeout de conexión no deja ninguna duda, así que se mira antes
     * que el timeout genérico. Un fallo que no se reconoce, o ninguno apuntado, es un 502: ante la
     * duda no se invita a repetir.</p>
     */
    static Outcome outcomeOf(Object failure) {
        boolean timeout = false;
        Throwable current = (failure instanceof Throwable throwable) ? throwable : null;
        // El tope es por si una cadena de causas se cerrara sobre si misma.
        for (int depth = 0; current != null && depth < 20; depth++, current = current.getCause()) {
            if (current instanceof CallNotPermittedException || current instanceof HttpConnectTimeoutException
                    || current instanceof ConnectException || current instanceof UnknownHostException
                    || current instanceof UnresolvedAddressException || current instanceof SSLHandshakeException) {
                return Outcome.NOT_SENT;
            }
            if (current instanceof TimeoutException || current instanceof HttpTimeoutException
                    || current instanceof SocketTimeoutException) {
                timeout = true;
            }
        }
        return timeout ? Outcome.TIMED_OUT : Outcome.BROKEN;
    }

    /**
     * Cuánto tiene que esperar el cliente, leído de la configuración real del circuito y no escrito
     * a mano: es el tiempo que va a tardar en dejar pasar la primera llamada de prueba, así que
     * reintentar antes solo suma peticiones rechazadas.
     *
     * <p>Antes era la constante {@code "30"}, puesta para casar con
     * {@code wait-duration-in-open-state: 30s}. Cambiar el YAML dejaba la cabecera mintiendo sin
     * que nada lo notara.</p>
     *
     * <p>Si el circuito todavía no está en el registro —no debería pasar, porque al llegar aquí ya
     * se ha ejecutado— se usa la configuración por defecto del propio registro. Nunca un literal.</p>
     */
    private long retryAfterSeconds(DownstreamService downstream) {
        CircuitBreakerConfig config = configOf(downstream);

        // getWaitIntervalFunctionInOpenState() es un Function<Integer, Long> y devuelve
        // milisegundos; el argumento es el numero de intento, que aqui siempre es el primero.
        long waitMillis = config.getWaitIntervalFunctionInOpenState().apply(1);

        // Hacia arriba y con minimo 1: un 'Retry-After: 0' invita a un reintento inmediato que el
        // circuito abierto va a rechazar igual.
        return Math.max(1, Duration.ofMillis(waitMillis).plusMillis(999).toSeconds());
    }

    private CircuitBreakerConfig configOf(DownstreamService downstream) {
        if (downstream == null) {
            return circuitBreakerRegistry.getDefaultConfig();
        }

        return circuitBreakerRegistry.find(downstream.circuitBreakerId())
                .map(circuitBreaker -> circuitBreaker.getCircuitBreakerConfig())
                .orElseGet(circuitBreakerRegistry::getDefaultConfig);
    }

    /**
     * Tras un {@code forward}, {@code getRequestURI()} devuelve {@code /fallback/...}. La ruta que
     * el cliente pidió de verdad queda en este atributo del servlet, y es la única que le sirve para
     * saber qué llamada suya ha fallado.
     */
    private String originalPath(HttpServletRequest request) {
        Object forwarded = request.getAttribute(RequestDispatcher.FORWARD_REQUEST_URI);
        return (forwarded instanceof String uri) ? uri : request.getRequestURI();
    }
}
