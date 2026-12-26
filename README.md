# mto-gateway

Puerta de entrada única a las APIs de infraestructura ferroviaria del dominio `MTO`. Es un API
Gateway construido con **Spring Cloud Gateway Server WebMVC** (el sabor servlet, no el reactivo)
sobre Spring Boot 4 y Java 25.

El gateway **no persiste nada** y **no decide permisos de negocio**. Lo que hace es:

- publicar un contrato de rutas estable y desacoplado de los caminos internos de cada servicio,
- autenticar en el borde (firma, emisor y vigencia del JWT del realm),
- dar a cada petición un identificador de correlación y propagarlo,
- resolver CORS para los clientes web,
- decir a cada servicio de dónde viene la llamada, sin creerse lo que diga el cliente,
- aislar fallos con timeouts y circuit breaker,
- exponer su propia salud y sus métricas.

Servicios detrás:

| Servicio | Qué expone |
|---|---|
| [`mto-configuration`](../mto-configuration) | Infraestructura ferroviaria: líneas, tramos, estaciones, vías, perfiles, ménsulas, seccionadores, paquetes de ejecución y los catálogos técnicos (LOV). |
| [`mto-stock`](../mto-stock) | Inventario: materiales, almacenes, movimientos, reservas, proyectos y conjuntos (BOM). |
| [`mto-maintenance`](../mto-maintenance) | Mantenimiento de catenaria: activos, órdenes preventivas y correctivas, turnos, inspecciones, defectos, materiales e informes. |
| [`mto-users`](../mto-users) | Administración de usuarios, roles y perfiles del realm sobre la Admin API de Keycloak. |
| [`mto-notification`](../mto-notification) | Registro de actividad del dominio y notificaciones: la bandeja de cada persona, el registro, los accesos y su administración. |
| [`mto-resources`](../mto-resources) | Personal, organización y flota: las personas y su jerarquía (jefe de equipo, supervisor, jefe de supervisores, jefe de mantenimiento, jefe de proyecto), los equipos con sus linemen y los vehículos de vía, de carretera y biviales con su ubicación. |
| [`mto-production`](../mto-production) | Control de producción de la obra: los partes diarios de los equipos de construcción y el avance por actividad, vía y paquete de ejecución. |

---

## Rutas

| Ruta pública | Destino | Ruta interna | Circuit breaker |
|---|---|---|---|
| `/api/configuration/actuator/**` | `MTO_CONFIGURATION_URL` | `/actuator/**` | no |
| `/api/configuration/**` | `MTO_CONFIGURATION_URL` | `/api/v1/configuration/**` | `mtoConfiguration` |
| `/api/stock/actuator/**` | `MTO_STOCK_URL` | `/actuator/**` | no |
| `/api/stock/**` | `MTO_STOCK_URL` | `/api/v1/inventory/**` | `mtoStock` |
| `/api/maintenance/actuator/**` | `MTO_MAINTENANCE_URL` | `/actuator/**` | no |
| `/api/maintenance/**` | `MTO_MAINTENANCE_URL` | `/api/v1/maintenance/**` | `mtoMaintenance` |
| `/api/users/actuator/**` | `MTO_USERS_URL` | `/actuator/**` | no |
| `/api/users/**` | `MTO_USERS_URL` | `/api/v1/users/**` | `mtoUsers` |
| `/api/notifications/actuator/**` | `MTO_NOTIFICATION_URL` | `/actuator/**` | no |
| `/api/notifications/**` | `MTO_NOTIFICATION_URL` | `/api/v1/notifications/**` | `mtoNotification` |
| `/api/resources/actuator/**` | `MTO_RESOURCES_URL` | `/actuator/**` | no |
| `/api/resources/**` | `MTO_RESOURCES_URL` | `/api/v1/resources/**` | `mtoResources` |
| `/api/production/actuator/**` | `MTO_PRODUCTION_URL` | `/actuator/**` | no |
| `/api/production/**` | `MTO_PRODUCTION_URL` | `/api/v1/production/**` | `mtoProduction` |
| `/actuator/**` | *el propio gateway* | — | — |

Tres detalles que evitan sorpresas:

1. **`/actuator/**` sin prefijo es el gateway**, no un servicio. La salud de `mto-stock` se pregunta
   en `/api/stock/actuator/health`; la del gateway, en `/actuator/health`.
2. **`stock` de puertas afuera es `inventory` de puertas adentro.** El servicio sirve en
   `/api/v1/inventory`; el nombre público lo fija el gateway. Que el servicio se llame por dentro de
   otra forma deja de ser un detalle que tengan que conocer sus clientes.
3. **El prefijo público no lleva versión** a propósito. `/api/configuration` es el contrato con el
   cliente y `/api/v1/configuration` es un detalle interno. El día que salga una `v2`, el cambio es
   una línea del YAML y no una migración de todos los clientes.

### Por qué `RewritePath` y no `StripPrefix`

Los prefijos público e interno no coinciden. `StripPrefix` solo **quita** segmentos de cabecera:
`/api/stock/materials` con `StripPrefix=2` queda en `/materials`, y el servicio sirve en
`/api/v1/inventory/materials`. Habría que encadenar `StripPrefix=2` + `PrefixPath=/api/v1/inventory`,
dos filtros cuyo orden relativo no se lee en el YAML. `RewritePath` hace el cambio completo en una
sola expresión:

```yaml
- RewritePath=/api/stock(?<segment>.*), /api/v1/inventory$\{segment}
```

Dos cosas de esa línea son deliberadas:

- **La barra invertida de `$\{segment}`.** Sin ella, el resolutor de placeholders de Spring
  intentaría resolver `${segment}` como una property al cargar el YAML. El propio filtro deshace el
  escape antes de aplicar el reemplazo.
- **El grupo va pegado al prefijo**, sin `/` delante, para que la barra separadora viaje dentro del
  grupo. Así `/api/stock` a secas se reescribe a `/api/v1/inventory` y no a `/api/v1/inventory/`.

### Añadir un servicio ferroviario nuevo

Son **dos bloques de YAML y ninguna línea de Java**. La correlación, el CORS, la seguridad y los
timeouts son globales y no saben qué rutas existen.

1. En `application.yaml`, añade el destino:

   ```yaml
   app:
     services:
       signalling:
         url: ${MTO_SIGNALLING_URL:http://localhost:8092}
   ```

2. Añade sus dos rutas: la de Actuator con un `order` bajo y la de la API con uno alto.

   ```yaml
   - id: mto-signalling-actuator
     uri: ${app.services.signalling.url}
     order: 6
     predicates: [ Path=/api/signalling/actuator/** ]
     filters:
       - RewritePath=/api/signalling/actuator(?<segment>.*), /actuator$\{segment}

   - id: mto-signalling-api
     uri: ${app.services.signalling.url}
     order: 16
     predicates: [ Path=/api/signalling/** ]
     filters:
       - RewritePath=/api/signalling(?<segment>.*), /api/v1/signalling$\{segment}
       - name: CircuitBreaker
         args:
           id: mtoSignalling
           fallbackUri: forward:/fallback/signalling
   ```

   > El `CircuitBreaker` va en **forma extendida** (`name:` + `args:`) a propósito. La abreviada
   > `CircuitBreaker=name=mtoSignalling,fallbackUri=...` se interpreta **por posición**: el
   > identificador del circuito acaba siendo la cadena literal `name=mtoSignalling` y el fallback se
   > pierde, sin que nada falle al arrancar. El síntoma es un 500 con la traza del proxy en lugar del
   > 503.

3. Declara su instancia en `resilience4j.circuitbreaker.instances`, añade `MTO_SIGNALLING_URL` a
   `.env.example`, a `compose.yaml`, a `application-docker.yaml` y a la tabla de este README, y añade
   un caso a `GatewayRoutingIntegrationTest`, otro a `GatewayFallbackIntegrationTest` y la ruta a la
   lista de `MtoGatewayApplicationTests`. El último que entró por aquí fue `mto-production`
   (`/api/production/**` → `/api/v1/production/**`, circuito `mtoProduction`, puerto 8091). El ejemplo
   usa el 8092 porque del 8080 al 8091 ya están ocupados (`mto-field` y su segunda réplica son el
   8087 y el 8088, el gateway el 8090 y `mto-production` el 8091).

Las sondas de salud del servicio nuevo quedan abiertas sin tocar nada: la regla de seguridad usa el
comodín `/api/*/actuator/health`. Lo que sí se declara en `FallbackController.SERVICES` es su nombre
legible y el id de su circuito, que es de donde sale el `Retry-After` del 503; un servicio que no
esté en ese mapa tampoco rompe nada — se usa el segmento de la URL como nombre y la configuración por
defecto del registro para la espera.

---

## Variables de entorno

Todas tienen valor por defecto salvo donde se indique. Copia `.env.example` a `.env` para
partir de una base.

| Variable | Por defecto | Para qué |
|---|---|---|
| `SERVER_PORT` | `8090` | Puerto del gateway |
| `SPRING_PROFILES_ACTIVE` | *(ninguno)* | `local` o `docker` |
| `MTO_CONFIGURATION_URL` | `http://localhost:8081` | Destino de `/api/configuration/**` |
| `MTO_STOCK_URL` | `http://localhost:8080` | Destino de `/api/stock/**` |
| `MTO_MAINTENANCE_URL` | `http://localhost:8083` | Destino de `/api/maintenance/**` |
| `MTO_USERS_URL` | `http://localhost:8084` | Destino de `/api/users/**` |
| `MTO_NOTIFICATION_URL` | `http://localhost:8086` | Destino de `/api/notifications/**` |
| `MTO_RESOURCES_URL` | `http://localhost:8089` | Destino de `/api/resources/**` |
| `MTO_PRODUCTION_URL` | `http://localhost:8091` | Destino de `/api/production/**` |
| `GATEWAY_CONNECT_TIMEOUT` | `2s` | Abrir el socket contra el servicio |
| `GATEWAY_READ_TIMEOUT` | `15s` | Plazo **total** de la llamada al servicio, desde que sale la petición hasta leer la respuesta entera; vencido sin haber recibido las cabeceras de la respuesta, 504. Ver [Timeouts y resiliencia](#timeouts-y-resiliencia) |
| `GATEWAY_CIRCUIT_BREAKER_TIMEOUT` | `20s` | Red de seguridad de Resilience4j |
| `GATEWAY_MAX_REQUEST_BODY_SIZE` | `21MB` | Lo más que mide el cuerpo de una petición; por encima, 413. Ver [Cuerpos y subidas](#cuerpos-y-subidas) |
| `KEYCLOAK_ISSUER_URI` | `http://auth.mto.local:8082/realms/mto` | Realm que emite los tokens |
| `KEYCLOAK_CLIENT_ID` | `mto-gateway-api` | Cliente del que se leen los roles de operación |
| `KEYCLOAK_AUDIENCE_VALIDATION_ENABLED` | `false` | Ver [Seguridad](#seguridad) |
| `KEYCLOAK_AUDIENCE` | *(vacío)* | Obligatoria si la anterior es `true` |
| `KEYCLOAK_JWK_SET_CONNECT_TIMEOUT` / `KEYCLOAK_JWK_SET_READ_TIMEOUT` | `2s` / `3s` | Descarga del JWK Set con el que se validan los tokens |
| `APP_CORS_ALLOWED_ORIGINS` | `http://localhost:4200,http://localhost:5173` | Lista separada por comas, sin comodines |
| `SERVER_FORWARD_HEADERS_STRATEGY` | `none` | `framework` solo detrás de un ingress de confianza |
| `GATEWAY_TRUSTED_PROXIES` | *(vacío)* | Proxies a los que se cree el `X-Forwarded-For`: IP o CIDR, separados por comas. Ver [De dónde viene la llamada](#de-dónde-viene-la-llamada) |
| `MANAGEMENT_ENDPOINTS_WEB_EXPOSURE_INCLUDE` | `health,info,prometheus` | Endpoints de Actuator publicados |
| `MTO_TRACING_ENABLED` | `true` | Exportar las trazas al colector (sin ello no se exporta ni viaja `traceparent` entre servicios; cada uno sigue con su `traceId` en el log) |
| `MTO_TRACING_SAMPLING_PROBABILITY` | `0.1` | Fracción de trazas muestreadas |
| `OTEL_EXPORTER_OTLP_TRACES_ENDPOINT` | `http://localhost:4318/v1/traces` | Colector OTLP |
| `SPRING_THREADS_VIRTUAL_ENABLED` | `true` | Hilos virtuales para el proxy bloqueante, también en el circuito |

> **Aviso sobre puertos.** En local, `mto-stock` escucha en el **8080**, `mto-configuration` en el
> **8081**, Keycloak en el **8082**, `mto-maintenance` en el **8083**, `mto-users` en el **8084**, el backoffice en el
> **8085**, `mto-notification` en el **8086**, `mto-field` en el **8087** y el **8088** (Actuator; no pasa por el gateway) y
> `mto-resources` en el **8089** (y `mto-production` en el **8091**, detrás del gateway). Por eso el gateway usa el 8090 y `MTO_STOCK_URL` apunta al
> 8080. Un gateway apuntando al 8082 arrancaría sin quejarse y devolvería 404 del proveedor de
> identidad, que se parecen mucho a un fallo de enrutado.

---

## Arranque en local

Requisitos: JDK 25 y los servicios de detrás en marcha (o cualquier cosa que responda en sus URLs).

```bash
# Con los valores por defecto
./mvnw spring-boot:run

# Con el perfil local: log de enrutado en DEBUG, que es lo que se quiere mientras se ajustan rutas
SPRING_PROFILES_ACTIVE=local ./mvnw spring-boot:run

# Apuntando a otros destinos
MTO_CONFIGURATION_URL=http://localhost:9001 \
MTO_STOCK_URL=http://localhost:9002 \
./mvnw spring-boot:run
```

En Windows PowerShell, `./mvnw.cmd` en lugar de `./mvnw`.

Build y tests:

```bash
./mvnw verify                                   # compila y pasa toda la suite
./mvnw test -Dtest=GatewayRoutingIntegrationTest # solo el enrutado
```

La suite **no necesita Docker**: el servicio de destino de las pruebas de enrutado es el
`HttpServer` del propio JDK en loopback.

### Con Docker

Lo habitual es levantarlo desde [`mto-platform`](../mto-platform), que trae la infraestructura
compartida del dominio y la imagen ya publicada:

```bash
cd ../mto-platform
docker compose --profile all up -d
./keycloak/apply-partials.sh
```

Para probar una construcción local del gateway contra esa misma infraestructura:

```bash
cp .env.example .env
docker compose up -d --build
```

`compose.yaml` levanta solo el gateway: no persiste nada y no tiene infraestructura propia.

---

## Llamadas de ejemplo

```bash
# Salud del propio gateway. No pide token.
curl -i http://localhost:8090/actuator/health

# Salud de cada servicio a traves del gateway. Tampoco piden token: comprobar que el enrutado
# funciona no deberia exigir montar Keycloak.
curl -i http://localhost:8090/api/configuration/actuator/health
curl -i http://localhost:8090/api/stock/actuator/health
curl -i http://localhost:8090/api/maintenance/actuator/health
curl -i http://localhost:8090/api/users/actuator/health
curl -i http://localhost:8090/api/notifications/actuator/health
curl -i http://localhost:8090/api/resources/actuator/health

# Una llamada de negocio. Sin token, 401 del gateway.
curl -i http://localhost:8090/api/stock/materials

# Con token. Llega a mto-stock como /api/v1/inventory/materials.
curl -i -H "Authorization: Bearer $TOKEN" \
     http://localhost:8090/api/stock/materials

# El identificador de correlacion, de ida y vuelta.
curl -i -H 'X-Correlation-Id: probe-123' \
     http://localhost:8090/api/stock/actuator/health
# ... la respuesta trae 'X-Correlation-Id: probe-123' y mto-stock ha visto ese mismo valor.
```

---

## El identificador de correlación

Cada petición lleva un `X-Correlation-Id` que aparece en tres sitios: la cabecera que sale hacia el
servicio, la cabecera de la respuesta y cada línea de log del gateway (`%X{correlationId}`). Es lo
que permite seguir una petición desde el navegador hasta `mto-stock` y volver.

- Si la petición ya trae uno **válido**, se conserva.
- Si no trae ninguno, o el que trae no es válido, se genera un UUID.
- **Válido** significa `[A-Za-z0-9._-]` y como mucho 64 caracteres (`app.correlation.max-length`).
  La validación no es cosmética: ese valor acaba escrito en los logs del gateway y de cada servicio por el que
  pasa la petición y en una cabecera saliente, de modo que un CR/LF permitiría partir la línea e inventarse entradas de log, o
  colar una cabecera entera contra el servicio de destino.
- Un valor inválido **se sustituye, no se rechaza**. Devolver un 400 convertiría una cabecera de
  traza —opcional y meramente informativa— en un motivo para tirar la petición.
- La respuesta la lleva **una sola vez**. `mto-configuration`, `mto-users` y `mto-notification` la
  devuelven también, y el proxy añade las cabeceras del servicio a las que el gateway ya puso: salía
  dos veces, y en el navegador `headers.get()` une los valores en uno (`"id, id"`).
  `RemoveCorrelationResponseHeaderFilter` quita la del servicio, que es el mismo valor: los tres
  aplican estas mismas reglas y el gateway solo les reenvía un identificador que las cumple.

Va implementado como filtro de servlet (`CorrelationIdFilter`) y no como filtro de ruta: el gateway
en su sabor servlet no tiene `default-filters`, así que un filtro de ruta habría que repetirlo en
cada bloque del YAML, no podría *generar* un valor, y no cubriría lo que nunca llega a enrutarse (el
Actuator del propio gateway, los *preflight*, los 404 sin ruta y los 401 de la cadena de seguridad).

---

## Seguridad

El gateway es el **borde de autenticación** y los servicios siguen siendo los dueños de la
**autorización**:

- El gateway comprueba que el token está firmado por el realm, que lo emitió quien dice y que sigue
  vigente, y rechaza el tráfico anónimo antes de gastar una conexión contra un servicio.
- Quién puede leer qué y quién puede borrar qué lo sigue decidiendo cada servicio de
  detrás, sobre sus datos. Duplicar aquí su matriz de roles crearía una segunda fuente
  de verdad que se desincronizaría con la primera ruta nueva.
- La cabecera `Authorization` viaja **intacta** aguas abajo. No se usa `TokenRelay`, que cambiaría el
  token del usuario por el del gateway: los servicios de detrás auditan a la persona, no al proxy.

**No hay un interruptor para apagar la seguridad**, igual que en los servicios de detrás: lo que
cambia entre entornos son las properties, no la existencia de la cadena de filtros. Con
`spring-boot-starter-security` en el classpath, un flag de ese tipo tampoco desactivaría nada —
quedarse sin `SecurityFilterChain` propio devuelve el control a la cadena por defecto de Boot, con
formulario de login, CSRF y sesiones delante de una API.

Abiertos sin token: `OPTIONS /**` (el *preflight* viaja sin `Authorization` por definición),
`/actuator/health`, `/actuator/health/**`, `/actuator/info`, `/fallback/**`, `/error` y las sondas de
los servicios (`/api/*/actuator/health`, `/api/*/actuator/info`). Esto último no abre nada nuevo: los
servicios ya sirven `/actuator/health` sin autenticar y con `show-details: when-authorized`.

El resto de `/actuator/**` del gateway —`prometheus` incluido, que enumera las rutas internas— pide
el rol de cliente `ops-metrics` (`ops-write` para POST y DELETE), los mismos nombres que usan los
servicios de detrás. Son roles **de cliente**, así que hay que declararlos en el cliente
`mto-gateway-api` del realm.

### Por qué la audiencia no se valida aquí

Las audiencias son **por servicio**: `mto-configuration` exige `aud ⊇ {mto-configuration-api}` y
`mto-stock` exige `aud ⊇ {mto-stock-api}`, `mto-maintenance` exige `aud ⊇ {mto-maintenance-api}`, `mto-users` exige `aud ⊇ {mto-users-api}`, `mto-notification` exige `aud ⊇ {mto-notification-api}` y `mto-resources` exige `aud ⊇ {mto-resources-api}`. Ningún token que circula hoy lleva una audiencia del
gateway. Si el gateway exigiera la suya, rechazaría tokens que los servicios sí aceptan; y si además
dejara pasar uno sin la audiencia del destino, el 401 llegaría **después** del gateway, que es el
fallo más confuso posible.

Por eso `KEYCLOAK_AUDIENCE_VALIDATION_ENABLED=false` de serie. El requisito previo —que el
*audience mapper* de `mto-frontend` emita `mto-gateway-api` junto a las audiencias de
los servicios en el mismo token— **ya está puesto** en el realm base de `mto-platform`, así que
activarla es solo cambiar dos variables:

```bash
KEYCLOAK_AUDIENCE_VALIDATION_ENABLED=true KEYCLOAK_AUDIENCE=mto-gateway-api ./mvnw spring-boot:run
```

Ponerla a `true` con `KEYCLOAK_AUDIENCE` vacío **no arranca**: un `@AssertTrue` de
`SecurityProperties` lo impide, porque una audiencia vacía apagaría la validación en tiempo de
petición y sin dejar rastro en el log.

El `JwtDecoder` se construye con el **JWK Set** y no con el descubrimiento por emisor: el
descubrimiento es una llamada HTTP bloqueante al crear el bean, así que el gateway no arrancaría si
Keycloak todavía no está listo. Con el JWK Set la descarga es perezosa y un reinicio simultáneo de la
plataforma deja de ser un fallo de arranque.

Esa descarga lleva plazo: 2 s para conectar y 3 s por lectura (`app.keycloak.http.jwk-set-*`,
`KEYCLOAK_JWK_SET_CONNECT_TIMEOUT` y `KEYCLOAK_JWK_SET_READ_TIMEOUT`), en vez de los 30 s y 30 s del
decodificador por defecto: con un Keycloak que acepta la conexión y no contesta, cada petición cuyo
token obliga a descargar el JWK Set se quedaba ese tiempo esperando en el gateway. Vencido, el token
se rechaza (401). No se sirve un JWK Set caducado si Keycloak no responde: Spring Security no ofrece
una forma limpia de hacerlo. Un plazo a cero o negativo impide arrancar.

### El cliente en Keycloak

El gateway aporta su propio cliente al realm con `keycloak/mto-gateway-partial-import.json`, igual
que hacen los servicios de detrás con los suyos. No va dentro del realm base: ese fichero
es el que **crea** el realm, y un compuesto que nombre un cliente que aún no existe aborta la
importación entera.

| Qué | Dónde |
|---|---|
| Cliente `mto-gateway-api` y sus roles `ops-metrics` / `ops-write` | `keycloak/mto-gateway-partial-import.json`, en **este** repo |
| `mto-ops` ampliado para cubrir también el gateway | `keycloak/mto-ops-cross-service.json`, en **`mto-platform`** |
| *Audience mapper* de `mto-frontend` hacia `mto-gateway-api` | `keycloak/mto-realm.json`, en **`mto-platform`** |

Lo aplica todo, en orden, el guion de la plataforma:

```bash
cd ../mto-platform && ./keycloak/apply-partials.sh
```

El orden importa: `mto-ops-cross-service.json` nombra `mto-gateway-api`, así que el cliente tiene
que existir antes. Sin ese paso, `/actuator/prometheus` del gateway queda cerrado incluso para quien
tiene el perfil `mto-ops` — una importación parcial **reescribe el rol entero**, de modo que el
fichero cross-service repite los permisos de todos los clientes de API y aplicarlo es lo que los junta.

`mto-platform/scripts/check_realm_consistency.py` recorre todos los ficheros en el orden en que se
aplican y falla si alguno nombra un cliente o un rol que todavía no existe.

---

## CORS

El gateway es la **única autoridad CORS** que ve el navegador. En su sabor servlet no trae CORS
propio: sus rutas son `RouterFunction` de Spring MVC, así que lo que aplica es el CORS de Spring Web
de siempre, mediante un `CorsConfigurationSource` que recoge `http.cors(...)`. La política se
configura en `app.security.cors`.

El gateway contesta el *preflight* sin reenviarlo, pone el `Access-Control-Allow-Origin` y rechaza
con un 403 el origen que no está en la lista antes de gastar una llamada contra un servicio. Lo que
deja pasar cruza el proxy **sin nada de CORS**, en los dos sentidos:

- **Hacia el servicio** se quitan `Origin` y las `Access-Control-*` (`RemoveCorsRequestHeadersFilter`).
  Los servicios ya no tienen CORS propio, pero lo tuvieron, registrado en `/**` y solo con el 4200.
  Mientras el gateway reenviaba `Origin`, ese CORS se volvía a aplicar: una llamada desde el 5173,
  que el gateway admite, acababa en el 403 del servicio, y una desde el 4200 volvía con dos
  `Access-Control-Allow-Origin`, que el navegador rechaza. Sin `Origin`, un servicio que traiga su
  propio CORS (uno nuevo, otra pila) no ve una petición CORS y no hace nada.
- **De vuelta** se quitan las `Access-Control-*` que traiga la respuesta y, de `Vary`, lo que nombra
  una cabecera de petición CORS (`RemoveCorsResponseHeadersFilter`). El `CorsFilter` del gateway
  escribe sus cabeceras antes de que exista la respuesta del servicio y el proxy *añade* las de
  este, así que cualquier `Access-Control-Allow-Origin` del servicio sería el segundo. Ninguno de
  los del dominio lo pone; esto cubre al que lo pusiera igualmente.

Los dos son beans `HttpHeadersFilter`, que el proxy aplica a todas las rutas: como la correlación,
no hay que declarar nada al añadir un servicio. Lo que contesta el propio gateway (su Actuator, los
401 y 403 de la cadena de seguridad, el 503 del fallback) no pasa por el proxy y solo lleva su CORS.
Un cliente que llame por su mismo origen a través de un proxy que quite `Origin`, como
`mto-frontend`, no hace CORS con el gateway y no necesita estar en la lista.

La cabecera de correlación y `Retry-After` **no se enumeran** en el YAML: las añade
`SecurityConfiguration`, la primera a `allowed-headers` y `exposed-headers` leyendo
`app.correlation.header-name`, de modo que su nombre vive en un solo sitio, y la segunda a
`exposed-headers`. El gateway *pone* las dos —la correlación en cada respuesta, `Retry-After` en el
503 del fallback—, así que tiene que exponerlas sea cual sea la configuración: sin exponerlas, el
navegador las ve llegar y no deja leerlas desde JavaScript, justo a quien tiene que pegar la
referencia en un informe de error o saber cuándo reintentar. Expuesta, `Retry-After` vale también
para los 429 y 503 de los servicios.

`allowed-origins` **no admite el comodín** y la aplicación no arranca si se pone: con
`allow-credentials` activo Spring lo rechaza en tiempo de ejecución, de modo que un `"*"` puesto para
salir del paso rompería cada *preflight* en vez de aflojar la política, y el fallo aparecería en la
consola del navegador, lejos de quien escribió la configuración.

---

## De dónde viene la llamada

Los servicios apuntan la IP de quien hace un cambio —la revisión de Envers de `mto-maintenance`,
`mto-stock`, `mto-configuration` y `mto-resources`— y la leen del **primer valor de
`X-Forwarded-For`**, porque detrás del gateway su `getRemoteAddr()` es el gateway. Esa cabecera la
escribe el gateway y nadie más (`ClientAddressRequestHeadersFilter`):

- **De lo que llega se quitan** `Forwarded`, todas las `X-Forwarded-*` y `X-Real-IP`. Lo que el
  cliente diga de sí mismo no cruza el proxy.
- **Hacia el servicio sale un único `X-Forwarded-For` con una sola dirección**: la del cliente tal
  como la vio el gateway. Al ser una sola, no hay «primer salto» que alguien pueda poner delante.
  No salen `X-Forwarded-Host`, `-Proto`, `-Port` ni `-Prefix`: ningún servicio construye URLs con
  ellas, y lo que no se manda no se puede falsificar.

Quién es el cliente lo decide `app.forwarded.trusted-proxies` (`GATEWAY_TRUSTED_PROXIES`), una lista
de direcciones o rangos CIDR, **vacía por defecto**:

| `trusted-proxies` | El cliente es |
|---|---|
| vacía | quien abrió la conexión con el gateway; su `X-Forwarded-For` no cuenta |
| con rangos | el primer salto que no es un proxy de confianza, leyendo el `X-Forwarded-For` que llegó **de derecha a izquierda** y empezando por quien abrió la conexión |

Cada proxy añade a la derecha la dirección de quien le llamó, así que solo se le cree un salto a
quien está en la lista. Lo que quede a la izquierda del primero que no lo está lo escribió el
cliente y se ignora: con el router delante, `X-Forwarded-For: 6.6.6.6, 203.0.113.7` es un cliente en
`203.0.113.7` que mandó un `6.6.6.6` falso. Un valor que no es una IP (`unknown`, un nombre, una
dirección con puerto) corta el recorrido, y quien llama sin ser de la lista es el cliente, diga lo
que diga. Solo se lee `X-Forwarded-For`, que es lo que pone el router; `Forwarded` (RFC 7239) no.

En OpenShift delante están el router (HAProxy), que añade la dirección real, y los pods que llaman
por el Service: el nginx de `mto-frontend`, que deja pasar el `X-Forwarded-For` del router, y
`mto-backoffice`, que llama servidor a servidor. La lista son los rangos **de esos proxies y solo de
ellos** (los nodos del router si corre en la red del host, o la red de pods): quien esté en un rango
de confianza escribe la IP que queda en la auditoría. Sin configurarla, lo que se apunta es la
dirección del router o del pod que llamó: poco útil, pero nunca elegida por el cliente. Un rango mal
escrito impide arrancar.

Nada de esto depende de `SERVER_FORWARD_HEADERS_STRATEGY`. Con `framework`, el
`ForwardedHeaderFilter` de Spring esconde las `X-Forwarded-*` y contesta en `getRemoteAddr()` el
primer valor de la lista, el que escribe cualquiera; el filtro lee la conexión y sus cabeceras de la
petición de Tomcat, por debajo de ese envoltorio. Tampoco de los filtros `X-Forwarded` de serie de
Spring Cloud Gateway ni de su `spring.cloud.gateway.server.webmvc.trusted-proxies`, que es una
expresión regular y, activada, reenvía también las `X-Forwarded-Host/Proto/Port/Prefix` del cliente:
este filtro corre el último y deja solo lo suyo. Es un bean `HttpHeadersFilter`, como los de CORS:
se aplica a todas las rutas sin declarar nada.

## Cuerpos y subidas

El gateway no interpreta el cuerpo de una petición: lo pasa al servicio byte a byte, con el
`Content-Type` que escribió el cliente. Importa sobre todo en las importaciones de
`mto-configuration` (`POST /api/configuration/profiles/jobs/import?dryRun=` y
`/lovs/jobs/import`), que suben un `.xlsx` como `multipart/form-data` —el maestro de perfiles pesa
3,3 MB— y contestan `202` con el trabajo.

- **El multipart no se interpreta aquí.** Spring Cloud Gateway deja `spring.servlet.multipart.enabled`
  en `false` (su `MultipartEnvironmentPostProcessor`), así que los topes de Spring
  (`spring.servlet.multipart.max-file-size`, 1 MB por defecto, y `max-request-size`, 10 MB) **no se
  aplican** en el gateway y el delimitador llega intacto. No hay que activarlo: con él, el
  `DispatcherServlet` consumiría el cuerpo antes de que el proxy lo reenviara.
- **El `Content-Type` no se retoca.** El `CharacterEncodingFilter` de Boot está apagado
  (`spring.servlet.encoding.enabled: false`): con él, Spring daba por UTF-8 toda petición que no
  dijera su juego de caracteres y el proxy se lo añadía a la cabecera hacia el servicio
  (`multipart/form-data;boundary=X;charset=UTF-8`, `application/merge-patch+json;charset=UTF-8`).
- **El tope es del gateway y es uno**: `app.request.max-body-size` (`GATEWAY_MAX_REQUEST_BODY_SIZE`,
  21 MB), para cualquier ruta. Por encima contesta **413** con su `application/problem+json`
  (`maxBodySize` en bytes y `correlationId`), sin llamar al servicio y sin contar para su circuito.
  Con `Content-Length` se rechaza sin leer nada; sin él (`Transfer-Encoding: chunked`, como sube
  `mto-backoffice`), en cuanto lo leído pasa del tope. Va detrás de la seguridad: sin token, 401.
  Ni Tomcat ni Spring ponen otro: `server.tomcat.max-http-form-post-size` (2 MB) solo cuenta
  formularios `x-www-form-urlencoded`, y `server.tomcat.max-swallow-size` (2 MB) no limita nada,
  solo decide cuánto cuerpo sin leer se descarta tras un rechazo antes de cerrar la conexión.
- **Por qué 21 MB.** Las dos aplicaciones web dejan elegir un fichero de hasta 20 MB y
  `mto-configuration` admite 20 MB de fichero y 20 MB de petición (`spring.servlet.multipart.*` allí).
  El cuerpo es el fichero más el envoltorio del multipart (unos cientos de bytes), así que el
  gateway deja un margen para no ser él quien rechace lo que el servicio aceptaría: el tope del
  fichero lo pone el servicio. Si se sube el del servicio, se sube este (y el
  `client_max_body_size` del nginx de `mto-frontend`).
- **El cuerpo se recibe entero antes de llamar al servicio** (`RequestBodyFilter`): hasta 256 KB en
  memoria —cualquier JSON— y, por encima, en un fichero temporal de `java.io.tmpdir` que se borra al
  terminar la petición (como mucho, el tope por subida en curso). El proxy por sí solo lo copia al
  vuelo, y entonces los timeouts hacia el servicio incluían lo que el cliente tardaba en mandarlo:
  una subida que tardara más de `GATEWAY_READ_TIMEOUT` en llegar acababa en el fallback, o
  en una conexión cortada, con el servicio sano, y contaba como fallo suyo para abrir el circuito.
  Ahora miden solo al servicio, y un cliente lento no le retiene una conexión. Lo que tarda el
  cliente lo acota Tomcat (`server.tomcat.connection-timeout`, 20 s sin recibir nada).

Lo prueba `GatewayRoutingIntegrationTest` con un multipart de 4 MB y de 20 MB (el mismo SHA-256, las
mismas partes y el mismo `Content-Type` en el servicio), con y sin `Content-Length`, por encima del
tope y con una subida más lenta que los timeouts.

## Timeouts y resiliencia

- Los timeouts se configuran con `spring.http.clients.connect-timeout` y `.read-timeout` — las claves
  en plural de Boot 4.1; las `spring.http.client.*` en singular están deprecadas. El proxy del
  gateway es un `RestClient` sobre el `ClientHttpRequestFactory` de Boot, así que es ahí y no bajo
  `spring.cloud.gateway` donde se ajustan.
  - `connect-timeout` (2 s) es abrir la conexión con el servicio.
  - `read-timeout` (15 s) es, con el cliente HTTP de la JDK —el que Boot usa aquí—, un **plazo total
    de la llamada**: cuenta desde que sale la petición hasta que se ha leído la respuesta entera
    (`JdkClientHttpRequest` cancela la petición al cumplirse, también a mitad del cuerpo). No es un
    máximo sin recibir bytes: un servicio que contesta despacio pero sin pausas se corta igual. El
    504 de abajo es el del plazo vencido **antes de recibir las cabeceras** de la respuesta; si vence
    con las cabeceras ya recibidas, a mitad del cuerpo, el corte ocurre fuera del filtro del circuito
    y el cliente ve el 500 genérico, no el 504.
- Cada ruta de API lleva un `CircuitBreaker` de Resilience4j con su `fallbackUri`. Cuando la llamada
  falla, la respuesta la da `FallbackController`, en `application/problem+json`, con el servicio
  concreto (`service`), la correlación (`correlationId`) y la ruta pedida (`instance`), en vez de un
  500 con la traza del proxy dentro. **Qué responde depende de si la petición llegó a salir**, y solo
  lo que se sabe que no salió invita a reintentar:

  | Qué pasó | Respuesta | Qué puede hacer el cliente |
  |---|---|---|
  | El circuito está abierto, la conexión se rechaza o no se abre en `connect-timeout`: la petición **no salió** | **503** con `Retry-After` (expuesta por [CORS](#cors)) | Reintentar pasado ese tiempo: no se hizo nada |
  | La petición salió y el servicio no contestó dentro de `read-timeout` (o lo cortó el `TimeLimiter`) | **504**, **sin** `Retry-After`; el detalle dice que no se sabe si la operación se hizo | Comprobar antes de repetir: el servicio pudo recibirla y terminarla después |
  | Cualquier otro fallo: el servicio leyó la petición y cerró o reseteó la conexión sin contestar, contestó algo que no es HTTP, o un fallo que el gateway no reconoce | **502**, **sin** `Retry-After`; el mismo aviso de que no se sabe si la operación se hizo | Comprobar antes de repetir: pudo hacerla antes de cortar |

  Antes todos eran el mismo 503 «reintenta», y una escritura que tardaba más de 15 s, o cuya
  respuesta se perdía, invitaba a repetirla sobre una que quizá ya estaba hecha. El gateway lo distingue por la excepción que el
  filtro `CircuitBreaker` deja en el atributo `MvcUtils.CIRCUITBREAKER_EXECUTION_EXCEPTION_ATTR` de la
  petición antes del `forward`: `CallNotPermittedException` (circuito abierto), una causa
  `ConnectException` / `HttpConnectTimeoutException` / `UnknownHostException` /
  `UnresolvedAddressException` / `SSLHandshakeException` en cualquier punto de la cadena (no conectó;
  se mira antes que el timeout, porque `HttpConnectTimeoutException` es hija de
  `HttpTimeoutException`), una causa `HttpTimeoutException` (el `read-timeout`) o `TimeoutException`
  (el `TimeLimiter`). Cualquier otro fallo (un `EOFException`, «Connection reset», un
  `ProtocolException`...) es el 502. El cuerpo del 504 y el del 502 son el mismo que el del 503, con
  su `status`, su `title` y su detalle:

  ```json
  {"title": "Gateway Timeout", "status": 504,
   "detail": "El servicio mto-stock no ha contestado a tiempo. No se sabe si la operación se hizo: compruébalo antes de repetirla.",
   "instance": "/api/stock/movements/outputs", "service": "mto-stock", "correlationId": "…"}
  ```

  ```json
  {"title": "Bad Gateway", "status": 502,
   "detail": "La llamada al servicio mto-stock ha fallado sin una respuesta válida. No se sabe si la operación se hizo: compruébalo antes de repetirla.",
   "instance": "/api/stock/movements/outputs", "service": "mto-stock", "correlationId": "…"}
  ```

  Las rutas de Actuator **no** llevan circuit breaker: son la sonda con la que se comprueba si el
  servicio está vivo, y taparla con un fallback es quedarse sin la única respuesta útil.
- El `Retry-After` de ese 503 **se lee de la configuración real del circuito**
  (`wait-duration-in-open-state`), no va escrito en el código: es el tiempo que va a tardar en dejar
  pasar la primera llamada de prueba, así que reintentar antes solo suma peticiones rechazadas.
- `GATEWAY_CIRCUIT_BREAKER_TIMEOUT` es mayor que el `read-timeout` a propósito: así gana el timeout
  HTTP y el error que se registra es el real del servicio, no una cancelación genérica. **Ojo:** el
  valor por defecto del `TimeLimiter` de Spring Cloud CircuitBreaker es de **1 segundo**, y sin
  sobreescribirlo cualquier consulta que pase de un segundo acabaría en el fallback.
- Con el `TimeLimiter`, el circuito no llama al servicio en el hilo de la petición: la manda a su
  propio executor y espera el resultado. Ese executor es por defecto un pool de **hilos de
  plataforma** que `spring.threads.virtual.enabled` no toca, así que cada llamada a la API seguía
  esperando a su servicio en un hilo del sistema operativo. `CircuitBreakerExecutorConfiguration` lo
  cambia por un hilo virtual por llamada (`circuit-breaker-N` en los logs), solo con los hilos
  virtuales activos. El `TimeLimiter` no cambia.
- Los dos timeouts cuentan desde que el gateway abre la llamada al servicio, con el cuerpo de la
  petición ya recibido ([Cuerpos y subidas](#cuerpos-y-subidas)): lo que tarde el cliente en subir
  un fichero no entra. El `202` de una importación llega en cuanto el servicio ha leído el fichero;
  el trabajo sigue aparte.

> **Streaming.** `read-timeout` es un plazo *total* de la llamada, no un tiempo máximo sin recibir
> bytes. Un SSE, un *long-poll* o una descarga que dure más de ese tiempo se corta por la mitad,
> aunque no deje de mandar bytes. Hoy no afecta a nada: los trabajos largos de `mto-configuration` devuelven `202` al momento y el
> cliente consulta el estado. Si algún día se publica un endpoint de streaming, la solución no es
> subir el timeout global —eso costaría el fallo rápido en todas las llamadas normales—, sino darle
> su propia ruta con su cliente.

---

## Trazado distribuido

El gateway exporta trazas a un colector **OTLP** con el mismo montaje que `mto-configuration`
(`spring-boot-starter-opentelemetry`, que en Boot 4 sustituye al par
`micrometer-tracing-bridge-otel` + `opentelemetry-exporter-otlp`).

Aquí importa más que en ningún otro servicio: **el gateway es el borde, o sea el único sitio donde
una traza debería empezar.** Sin esto, cada servicio abría su propia traza y no había forma de ver
una petición de punta a punta.

Qué hace en concreto:

- Si la petición **no** trae `traceparent`, el gateway abre la traza y lo inyecta hacia el servicio
  de destino.
- Si **sí** lo trae, la continúa: mismo `trace-id`, `span-id` nuevo para el salto por el gateway.
- La cabecera sale **una sola vez**. No es una obviedad: el proxy copia todas las cabeceras
  entrantes y además la instrumentación del `RestClient` inyecta la suya, así que un `traceparent`
  duplicado —que dejaría al servicio de destino eligiendo cuál respeta— era un desenlace posible.
  Lo fija `GatewayTracingIntegrationTest`.
- Cada línea de log lleva los tres identificadores:
  `[mto-gateway,<traceId>,<spanId>,<correlationId>]`.

Dos cosas que conviene saber:

> **El muestreo bajo no rompe la cadena.** Con `MTO_TRACING_SAMPLING_PROBABILITY=0.1` solo se
> registra el 10% de las trazas, pero un span **no** muestreado sigue propagando su `traceparent`
> con el flag `00`, así que la correlación entre servicios se mantiene. Muestrear el 100% en un
> servicio con tráfico real es caro y casi nunca hace falta.

> **La cadena está completa.** El gateway y los servicios de detrás llevan el mismo montaje, así que
> una petición se sigue entera, por ejemplo: gateway → `mto-configuration` → (cola de RabbitMQ) → `mto-stock`. El salto por la
> cola también: `mto-configuration` escribe `traceparent`/`tracestate` en las cabeceras AMQP al
> publicar desde el outbox, y el consumidor de `mto-stock` los continúa
> (`spring.rabbitmq.listener.simple.observation-enabled`).

### Dónde se ven las trazas

El colector es un **Jaeger** *all-in-one*. Habla OTLP de forma nativa, así que no hace falta un
OpenTelemetry Collector delante: el gateway y los servicios exportan directamente a él. Lo levanta
`mto-platform`, con el resto de la infraestructura compartida (Keycloak incluido); ni el gateway ni
los servicios llevan uno, porque el `compose.yaml` de cada uno es solo su aplicación.

| | |
|---|---|
| Interfaz web | http://localhost:16686 |
| Ingesta OTLP por HTTP | `4318` — la que usan el gateway y los servicios |
| Ingesta OTLP por gRPC | `4317` |

Todos lo alcanzan por el mismo nombre, **`otel.mto.local`**, resuelto por el host con
`extra_hosts` — el mismo idioma que con Keycloak (`auth.mto.local`). Al ser uno solo, publicado en
el host, recibe todas las trazas, así que una petición que empieza aquí y termina en `mto-stock` se ve
entera en un solo visor. Un colector alcanzable solo dentro de cada stack dejaría cada traza
distribuida partida entre visores distintos.

Fuera de compose (`mvnw spring-boot:run`) ese nombre no resuelve: ahí vale el valor por defecto,
`http://localhost:4318/v1/traces`, con el Jaeger publicado en el host.

Las trazas **no se persisten**: Jaeger las guarda en memoria y se pierden al parar el contenedor.
Persistirlas pediría Elasticsearch o Cassandra detrás, que es mucho aparato para mirar una traza
mientras se depura.

Las métricas OTLP van **apagadas** (`management.otlp.metrics.export.enabled: false`): el starter
arrastra también un registro OTLP de métricas y, sin eso, el gateway las empujaría a un colector
*además* de exponerlas en `/actuator/prometheus`. Misma decisión que en `mto-configuration`.

El `X-Correlation-Id` **no** se sustituye por la traza y las dos identidades conviven: el de
correlación es legible, lo puede teclear una persona en una incidencia, y sobrevive a que el trazado
esté apagado o a que el span no se muestree. Tampoco se propaga como *baggage* de OpenTelemetry —la
plataforma no usa baggage en ningún sitio, así que hacerlo aquí sería inventar comportamiento nuevo.

---

## Observabilidad

- `/actuator/health`, `/actuator/health/readiness`, `/actuator/health/liveness`, `/actuator/info` y
  `/actuator/prometheus`, el mismo juego que los servicios de detrás, para que un solo *job* de
  Prometheus los recoja a todos.
- El estado de los circuitos aparece en `/actuator/health` como componente informativo, pero **no**
  decide el estado global: un circuito abierto significa que `mto-stock` está mal, no el gateway, y
  no debe sacarlo del balanceador.
- El perfil `local` sube a `DEBUG` el log de `org.springframework.cloud.gateway`, que publica la
  tabla de rutas al arrancar y el detalle de qué ruta encaja con cada petición. Es lo primero que hay
  que mirar cuando algo devuelve 404 y no se sabe si el 404 es del gateway o del servicio.
- No existe un endpoint `/actuator/gateway` en el sabor servlet; el del gateway reactivo no aplica
  aquí.

---

## CI y despliegue

`.github/workflows/ci.yml` tiene dos trabajos:

- **`test`** — en cada `push`, `pull_request` y `workflow_dispatch`: `checkout` → JDK 25 (temurin,
  con caché de Maven) → `./mvnw -B --no-transfer-progress verify` → subida de los informes de
  Surefire. Es la misma forma que el `ci.yml` de `mto-configuration` y `mto-stock`.
- **`image`** — construye la imagen con Buildx **siempre**, también en los *pull request*. Antes solo
  se construía al entrar en `master`, de modo que un `Dockerfile` roto no se descubría hasta después
  de fusionar, justo cuando ya no hay nadie mirando.
  - En un PR la imagen no se publica: se carga en el demonio local del runner y se le pasa un
    **smoke test** que la arranca sin ningún servicio detrás y espera a que `/actuator/health`
    responda. Construir no prueba que el contenedor arranque; esto sí, y de paso comprueba que el
    gateway levanta sin base de datos, sin Keycloak y sin destinos. Lo arranca con un UID cualquiera
    del grupo 0 (`--user 1000680000:0`), como OpenShift con la SCC `restricted-v2`: la imagen corre
    con el `USER 1001` numérico y `/app` es del grupo 0, así que funciona con cualquiera de los dos.
  - En `push` a `master` se publica en **GHCR** como `ghcr.io/<owner>/mto-gateway`, con las
    etiquetas `sha-<corto>` y `latest`. Se autentica con el `GITHUB_TOKEN` del propio workflow
    (`permissions: packages: write`), así que **no hay ningún secreto que dar de alta**.

### Promocionar una imagen

`.github/workflows/promote.yml` se lanza a mano (*Actions → Promote image → Run workflow*) y le pone
una etiqueta estable a una imagen que ya existe:

| Entrada | Por defecto | Qué es |
|---|---|---|
| `source_tag` | `latest` | La etiqueta que se quiere promocionar, normalmente un `sha-<corto>` concreto |
| `target_tag` | `stable` | El nombre fijo al que apunta quien despliega |

Usa `docker buildx imagetools create`, que **copia el manifiesto y no las capas**: no descarga ni
reconstruye nada, así que lo que queda etiquetado es exactamente el mismo digest que se probó.
Reconstruir desde el mismo commit no daría esa garantía. El resumen del workflow deja escrito el
digest, quién promocionó y el `docker pull` listo para copiar.

No hay paso de despliegue automático: no hay todavía un entorno al que desplegar. El día que lo
haya, se engancha en ese workflow — el digest ya está resuelto y elegido a mano, que es justo la
parte que no conviene automatizar a ciegas. Para desplegar mientras tanto:

```bash
# Por digest y no por etiqueta: la etiqueta se mueve, el digest no.
docker pull ghcr.io/<owner>/mto-gateway@sha256:<digest>
docker run -d --name mto-gateway -p 8090:8090 \
  -e MTO_CONFIGURATION_URL=http://mto-configuration-api:8080 \
  -e MTO_STOCK_URL=http://mto-stock-app:8080 \
  -e MTO_MAINTENANCE_URL=http://mto-maintenance-app:8080 \
  -e MTO_USERS_URL=http://mto-users-app:8080 \
  -e MTO_NOTIFICATION_URL=http://mto-notification-app:8080 \
  -e MTO_RESOURCES_URL=http://mto-resources-app:8080 \
  -e KEYCLOAK_ISSUER_URI=https://auth.example.com/realms/mto \
  -e APP_CORS_ALLOWED_ORIGINS=https://mto.example.com \
  ghcr.io/<owner>/mto-gateway@sha256:<digest>
```

La primera vez, el paquete de GHCR nace privado: hay que darle acceso al repositorio o hacerlo
público desde *Packages* en GitHub.

---

## Estructura

```
src/main/java/com/alejandro/mtogateway/
├── MtoGatewayApplication.java
├── configuration/CircuitBreakerExecutorConfiguration.java  el circuito en hilos virtuales
├── configuration/security/
│   ├── SecurityConfiguration.java              cadena de filtros, CORS y JwtDecoder
│   ├── SecurityProperties.java                 app.security (record @Validated)
│   ├── SecurityRoles.java                      ops-metrics / ops-write
│   ├── JwtAudienceValidator.java               copia literal de la de los servicios de detrás
│   ├── KeycloakJwtAuthenticationConverter.java claims -> autoridades
│   └── GatewayAuthenticationErrorHandler.java  401 y 403 como problem+json
├── filter/
│   ├── CorrelationIdFilter.java                X-Correlation-Id
│   ├── ClientAddressRequestHeadersFilter.java  un único X-Forwarded-For, el que vio el gateway
│   ├── ForwardedProperties.java                app.forwarded (proxies de confianza)
│   ├── CorrelationIdProperties.java            app.correlation
│   ├── RequestBodyFilter.java                  el cuerpo, recibido antes de llamar y con su tope (413)
│   ├── RequestBodyLimitProperties.java         app.request (el tope)
│   ├── RemoveCorrelationResponseHeaderFilter.java sin la correlación del servicio de vuelta
│   ├── RemoveCorsRequestHeadersFilter.java     sin Origin ni Access-Control-* hacia el servicio
│   └── RemoveCorsResponseHeadersFilter.java    sin Access-Control-* ni su Vary de vuelta
└── controller/
    └── FallbackController.java                 503 si la llamada no salió, 504 si no hubo respuesta a tiempo, 502 en otro fallo

keycloak/
└── mto-gateway-partial-import.json             cliente mto-gateway-api y sus roles de operación

src/main/resources/
├── application.yaml                            rutas, timeouts, tope del cuerpo, seguridad, CORS, resiliencia
├── application-local.yaml                      log de enrutado en DEBUG
└── application-docker.yaml                     destinos por nombre de servicio

src/test/java/com/alejandro/mtogateway/
├── MtoGatewayApplicationTests.java             arranque sin base de datos, rutas enlazadas
├── ClientAddressRequestHeadersFilterTest.java  a quién se cree el X-Forwarded-For, sin contexto de Spring
├── CorrelationIdFilterTest.java                los filtros de la correlación, sin contexto de Spring
├── CorsHeadersFiltersTest.java                 los filtros de cabeceras CORS, sin contexto de Spring
├── GatewayRoutingIntegrationTest.java          enrutado, correlación, seguridad, CORS, X-Forwarded-For y subidas multipart de verdad
├── GatewayTracingIntegrationTest.java          la traza nace y se propaga una sola vez
├── GatewayCorsHeaderNameTest.java              CORS sigue a app.correlation.header-name
├── GatewayFallbackIntegrationTest.java         qué ve el cliente con el servicio caído
└── CircuitBreakerExecutorConfigurationTest.java el circuito llama en un hilo virtual
```
