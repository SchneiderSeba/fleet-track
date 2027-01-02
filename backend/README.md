# Backend de FleetTrack

Spring Boot coordina la autenticación, el registro de dispositivos, la recepción de telemetría y la consulta de rutas. PostgreSQL/PostGIS guarda los datos y Flyway aplica las migraciones. Redis Streams ayuda a avisar al procesador de eventos pendientes.

| Código | Responsabilidad |
| --- | --- |
| [FleetTrack.java](src/main/java/ie/fleettrack/FleetTrack.java) | Arranque y activación de tareas programadas |
| [Auth.java](src/main/java/ie/fleettrack/Auth.java) | Inicio de sesión, verificación de contraseña, emisión y validación de JWT y permisos por rol |
| [PhoneGps.java](src/main/java/ie/fleettrack/PhoneGps.java) | Registra el teléfono, confirma lecturas vía Traccar y guarda los estados GPS y de sincronización |
| [Telemetry.java](src/main/java/ie/fleettrack/Telemetry.java) | Recibe el reenvío de Traccar, guarda eventos, procesa pendientes y confirma eventos del simulador |
| [Tracking.java](src/main/java/ie/fleettrack/Tracking.java) | Estado de dispositivos, historial, analítica, configuración de simulación y coordinación de reconstrucciones |
| [Trips.java](src/main/java/ie/fleettrack/Trips.java) | Asigna viajes y guarda salida, llegada y dispositivo GPS de seguimiento |
| [LiveUpdates.java](src/main/java/ie/fleettrack/LiveUpdates.java) | Valida el JWT del WebSocket y envía avisos periódicos para refrescar el panel |
| [Administration.java](src/main/java/ie/fleettrack/Administration.java) | Gestiona flotas, vehículos, conductores, dispositivos y usuarios con alcance por organización |

## Flujo de una lectura

```mermaid
flowchart LR
    A["Teléfono"] --> B["PhoneGps"]
    B --> C["Traccar"]
    C --> D["Telemetry"]
    D --> E["telemetry_inbox"]
    D --> F["Redis Streams"]
    E --> G["Procesador de pendientes"]
    F --> G
    G --> H["gps_positions"]
    H -->|"Consulta de confirmación"| B
    H --> I["Tracking"]
    I -->|"Historial REST"| J["Dashboard"]
```

El procesador deduplica por dispositivo y evento. Guarda el punto y marca la entrada como procesada en la misma transacción. Si Redis queda inaccesible, el procesador también consulta la bandeja de entrada en PostgreSQL. Las tareas de reconstrucción consultan las posiciones y los eventos de señal. El backend guarda las estimaciones en `reconstruction_attempts` y puede invalidarlas cuando llega una lectura real tardía.

## Contratos de uso

- `POST /api/login` devuelve un JWT y el tipo de usuario. `DRIVER` usa `/api/phone/**`. `ADMIN` consulta y administra la flota. El backend valida que la cuenta sigue activa y conserva el tipo de la sesión.
- `GET /api/admin/drivers` lista las cuentas `DRIVER` activas. La asignación de vehículos o viajes usa el ID de esa cuenta.
- `PUT /api/admin/vehicles/{id}` rechaza nuevas asignaciones a conductores deshabilitados con HTTP 409, incluso si figuraban activos cuando se abrió el selector. El bloqueo de organización compartido con la edición de usuarios y la lectura `FOR SHARE` validan el estado hasta el commit. Se pueden editar otros campos sin quitar una asignación previamente existente a un conductor deshabilitado, o elegir `driverUserId: null` para retirarla. No se modifican los viajes ni los períodos históricos de GPS. El rol y la organización del conductor siguen siendo obligatorios.
- `GET /api/vehicles` devuelve vehículos y su última lectura. `GET /api/vehicles/{id}/history` acepta `from` y `to` y devuelve puntos ordenados, señales e intentos. Sin fechas usa las 24 horas anteriores al último punto. Devuelve hasta 10.000 puntos e indica si el intervalo se truncó.
- `/internal/**` usa una clave de servicio y queda fuera del proxy público, excepto la lectura agregada opt-in de MyAdmin descrita abajo. `/ws` envía avisos de refresco. El contenido de la flota se consulta por REST con los permisos de la sesión.
- `/api/admin/trips` permite crear y monitorear viajes de la organización. `/api/phone/trips` lista los viajes de la cuenta autenticada y permite registrar salida y llegada. El teléfono que inicia el viaje es la fuente de las posiciones del viaje.
- `GET /api/admin/trips/{id}/history` y `GET /api/phone/trips/{id}/history` devuelven el historial del dispositivo asociado entre la salida y la llegada. El conductor solo puede leer su viaje. Se devuelven hasta 20.000 puntos y se indica si se alcanzó el límite.

Consulta el [esquema de datos](../DataBase.md), la [configuración de Compose](../docker-compose.yml) y la [prueba de integración GPS](../tests/README.md).

## Recuperación de telemetría móvil

- `POST /api/phone/trackers/{browser}/positions` confirma `committed: true` solo cuando el punto ya existe en PostgreSQL. Reintentar el mismo `eventId` conserva la deduplicación del flujo Traccar.
- `POST /api/phone/trackers/{browser}/signal-events` guarda transiciones `LOST` / `VALID` sin asumir coordenadas. Responde `committed: true` tras persistir o reconocer el mismo evento. Rechaza estados inválidos y dispositivos de otra cuenta.
- `POST /api/phone/trackers/{browser}/heartbeat` recibe `synced` para mostrar que el teléfono sigue enviando su cola o que ya ha terminado. Una lectura aislada actualiza la última conexión, pero no cambia un estado de sincronización anunciado como pendiente. El pulso de conectividad no requiere un punto GPS.

## Horas de trabajo

WorkHours.java expone /api/phone/work-hours (consulta propia, start, pulse y stop) y /api/admin/work-hours (consulta de organización y PUT por ID con corrección auditada). La reapertura o el reintento con el mismo identificador devuelve esa jornada incluso si ya está cerrada y existe una jornada posterior. El cierre reintentado es idempotente y se aplica solo al identificador de la jornada autenticada. Véase [ADR 0006](../docs/adr/0006-work-hours.md).

Los contratos explícitos de `WorkHoursResponses` distinguen el resumen paginado, las interrupciones, las correcciones y el inicio de turno. El listado histórico mantiene sus claves planas y los detalles incluidos; las respuestas en `snake_case`, los tiempos con microsegundos del cursor y las rutas de conductor/administrador no cambian.

## Despacho de viajes

- ADMIN: `GET/POST /api/admin/trips` consulta o crea; `GET/PUT /api/admin/trips/{id}/plan` carga y edita el plan; `POST /api/admin/trips/{id}/cancel` cancela; `GET /api/admin/trips/{id}/changes` lista actor, fecha y valores anteriores y nuevos. PUT recibe `{version, plan}` y la cancelación recibe `{version}`; una versión desactualizada devuelve HTTP 409.
- Un viaje puede cambiarse únicamente mientras no haya iniciado ni sido cancelado. La cancelación no borra el viaje y queda visible para su conductor, sin botón de inicio. Un cambio de conductor quita el viaje de la lista del anterior. Los endpoints siguen aislados por organización.
- En PostgreSQL, crear, editar, cancelar e iniciar toman un bloqueo transaccional sobre la fila de la organización antes de validar. Se comparan ventanas previstas `[salida, llegada)` de viajes pendientes o activos con el mismo conductor o vehículo; los viajes adyacentes se permiten. Un cruce devuelve HTTP 409 con el recurso afectado. Los registros anteriores a V10 no se modifican retroactivamente ni se inventa auditoría para ellos.

### Páginas de despacho e historial cerrado (V29)

`GET /api/admin/trips/page` filtra por `driver`, intervalo planificado superpuesto `from`/`to` y `status`; `GET /api/phone/trips/page` devuelve solo las asignaciones del conductor. Ambos entregan `items` y un cursor `next` de fecha e ID en orden descendente. Las listas `/active` se consultan aparte y la posición más reciente se busca solo para el viaje seleccionado en `GET /api/admin/trips/{id}`. Los listados anteriores conservan su contrato para clientes existentes.

`GET .../{id}/history-revision` usa las mismas reglas de acceso que el historial completo y devuelve una revisión pequeña. La versión cambia al persistir GPS tardío, señales, reconstrucciones y cambios relevantes para las estadísticas del viaje cerrado. La revisión incluida en el historial completo comparte su snapshot de base de datos. Una pista de actividad de otro dispositivo no requiere volver a cargar la ruta.

## Historial para reproducir rutas

El histórico de una asignación (ADMIN o el DRIVER asignado) devuelve `gaps[].reason` y `replacedEstimates`. Los intentos reemplazados se consultan aparte; el histórico por vehículo mantiene los campos `status`, `active` y `result`, incluyendo los intentos `SUPERSEDED`. Por viaje se incluyen hasta 200 geometrías reemplazadas dentro de la ventana y del perfil vial del viaje.

Si una lectura persistida cae entre las dos anclas, ambos históricos excluyen inmediatamente la geometría anterior de la vista vigente, incluso antes de que el procesador marque el intento `SUPERSEDED`. El intento mantiene su geometría para inspección, mientras que los nuevos huecos **entre lecturas consecutivas** se evalúan por separado. Sin anclas, perfil o evidencia suficiente, el historial no crea posiciones ni rutas.

### Reconstrucción incremental (V27)

Cada posición o cambio de señal confirmado registra trabajo en PostgreSQL en la misma transacción. Cada ciclo toma hasta 128 marcas nuevas y 32 marcas ya sincronizadas; busca solo los puntos anterior y posterior del dispositivo. Un punto tardío archiva el estimado que cruza su fecha y evalúa por separado los dos tramos vecinos. Las pérdidas explícitas sin perfil esperan una recuperación y la sincronización del dispositivo, sin repetir lecturas históricas en cada ciclo. Los perfiles de viaje vigentes se resuelven dentro de la organización del dispositivo.

La migración registra el límite histórico por dispositivo sin copiar todas las lecturas. El conciliador avanza por páginas de hasta 400 fechas y cede ante el tráfico nuevo. El envío al reconstructor sigue limitado a cuatro intentos pendientes por ciclo. El registro `Reconstruction scan` informa cantidad de marcas procesadas, duración en milisegundos y antigüedad de la marca lista más vieja. Los estimados ya sustituidos conservan su resultado para auditoría.

## Asociación del teléfono con el vehículo

- `GET /api/phone/trackers/{browser}` consulta el nombre del dispositivo y del vehículo del conductor sin crear registros ni abrir jornadas. `POST /api/phone/trackers/{browser}?attach=true` puede vincular el teléfono autenticado al único vehículo actualmente asignado si está libre. Un POST sin `attach` conserva la sincronización de registros sin intentar vincular. Los dispositivos anteriores conservan el identificador de Traccar cuando se verifica su titularidad (V20).
- El vínculo persiste entre sesiones. La cuenta debe estar activa, ser conductora y pertenecer a la misma organización. El segundo navegador, un GPS fijo existente y las asignaciones ambiguas no producen reemplazos. Si Administración quita o cambia el conductor o deshabilita su cuenta, se cierra el período automático; no se modifica una asignación de hardware.
- `GET /api/admin/devices` entrega `name`, `vehicle_id`, `vehicle_name` y `automatic_link`. El panel y la ficha usan el mismo nombre abreviado `Driver phone XXXX`. El vehículo independiente de un teléfono vinculado queda disponible para consultar su historial previo, pero no se cuenta como otro vehículo en vivo.
- El historial de vehículos usa períodos de captura. Los puntos anteriores al enlace, aunque lleguen tarde, no pasan al vehículo. Tampoco se dibujan reconstrucciones que atraviesen un cambio de vínculo. El historial de un viaje conserva la identidad que se registró al iniciarlo.

El historial de vehículos identifica muestras del simulador y expone `simulation_trace` acotado desde la misma entrada de telemetría que produjo cada posición. Incluye la ejecución, ordinal y vértices viales cruzados desde la muestra anterior; las posiciones históricas sin metadato se conservan. No cambia el esquema ni se usa esa geometría como entrada del motor de reconstrucción.

### Limpieza de simulación

`GET /api/simulation/vehicles` lista los dispositivos registrados por el simulador y su motivo de protección, si corresponde. `DELETE /api/simulation/vehicles/{id}?confirm=true` elimina uno; `DELETE /api/simulation/vehicles?confirm=true` elimina todos los elegibles y devuelve los IDs protegidos. Solo puede operar un administrador de la organización demo. Los viajes despachados, asignaciones de conductor, documentos y vínculos de GPS real se conservan; una referencia protege el vehículo completo.

La limpieza elimina del backend las posiciones, señales, latidos, cola de entrada y reconstrucciones del dispositivo, detiene el simulador y deja una solicitud durable para borrar su dispositivo en Traccar y sus registros locales. No se puede iniciar otra simulación hasta el acuse del worker. Cada baja rota la generación para que una lectura retrasada no reaparezca al reutilizar el ID. V13 adopta solo los vehículos del simulador anterior que coinciden con la estructura original y no tienen indicios de administración manual.

### Paradas confirmadas y llegada estimada

- `GET /api/admin/trips/{id}/stops` y `GET /api/phone/trips/{id}/stops`: paradas ordenadas, resolución explícita y estimaciones opcionales. Sólo la organización y, para el conductor, su viaje asignado.
- `PUT /api/admin/trips/{id}/stops`: reemplaza el plan de hasta 25 paradas con nombre y coordenadas, únicamente antes de la salida y con `dispatch_version` vigente. Las notas libres existentes se conservan.
- `POST /api/phone/trips/{id}/stops/{ordinal}`: el conductor confirma `VISITED` o registra `SKIPPED` con motivo mientras el viaje está activo. GPS dentro de 75 m sólo sugiere proximidad. La app muestra como próxima la primera parada pendiente.
- El ETA de destino proyecta las dos posiciones GPS más recientes sobre la línea planificada abierta y simple y extrapola el progreso observado. La fracción de avance, la longitud y la distancia al corredor se calculan sobre geografía WGS84 (esferoide, metros reales) con PostGIS 3.5; los límites de 65 m de corredor, 30 m de avance y 75 m/s no dependen de la escala de Web Mercator. Se abstiene sin avance suficiente, con observaciones fuera del corredor, velocidad inconsistente o una última observación de 30 segundos o más. No estima tráfico, tiempo de estancia ni desvíos; si no hay evidencia suficiente la vista conserva la estimación de horario, marcada como tal.

### Fotos de Administración

Los cuatro recursos administrativos admiten `GET`, `PUT` multipart (campo `photo`) y
`DELETE` en `/api/admin/{fleets|vehicles|devices|users}/{id}/photo`. Solo un ADMIN de
la misma organización puede operar sobre la foto. La lista devuelve una revisión,
no los bytes. Se aceptan JPEG/PNG de hasta 2 MiB, 4096 px por lado y 12 megapíxeles.
El servidor decodifica y vuelve a codificar como JPEG de hasta 768 px por lado,
sin copiar metadatos. La descarga autenticada se sirve sin caché.

### Centro de alertas operativas

El backend evalúa las condiciones cada 5 segundos (PostgreSQL/PostGIS, sin canales
externos). Un ADMIN puede consultar `GET /api/admin/alerts` (hasta 200, abiertas
primero), reconocer una alerta con `POST /api/admin/alerts/{id}/acknowledge` y
consultar o ajustar los umbrales de su organización con `GET/PUT /api/admin/alerts/rules`.
El reconocimiento no cierra el incidente. El primer reconocimiento se conserva
aunque se repita la solicitud. Se distingue **Recovered** de **Monitoring ended**.

Por defecto: 45 s sin contacto, 15 s de pérdida explícita de GPS mientras hay
contacto, y 30 s de lecturas consecutivas fuera de un corredor de 100 m en un viaje
activo con ruta planificada. Se usa el último heartbeat o una captura reciente
(no la entrega tardía de un punto antiguo). La pérdida de red no se convierte
en pérdida de GPS. Sin evidencia reciente de retorno no se cierra un desvío.
No se infiere un desvío de una estimación, una muestra aislada o un hueco de más
de 30 s; la incertidumbre de la observación amplía el corredor para abrirlo.

Los GPS fijos se monitorizan una vez que reportan. Los teléfonos se vigilan en
un viaje activo o si están vinculados a un vehículo y su conductor tiene una
jornada abierta. Se excluyen teléfonos sin actividad esperada y vehículos
del simulador retirados, fuera del número configurado o con la simulación pausada.

## Inventario (puntos 17–19)

La unidad de medida de cada artículo se asigna al crearlo y es inmutable incluso sin existencias: `PUT /api/admin/inventory/items/{id}` rechaza un cambio con 409, conserva los demás campos editables y no modifica saldos, pedidos ni movimientos. V33 protege la misma regla en PostgreSQL mediante un trigger, sin reescribir datos.

`/api/admin/inventory` consulta catálogo, ubicaciones, saldos, los últimos 100 movimientos y coste de consumo por vehículo. Los POST a `/items`, `/locations` y `/movements` validan el ámbito de la organización; `PUT /items/{id}` actualiza catálogo y mínimo sin convertir equipos serializados a granel. El recuento recibe la cantidad física absoluta y calcula el ajuste dentro de la transacción.

**Reintentos de movimientos (V31).** El POST a `/api/admin/inventory/movements` admite `operationId` UUID. Clave única por organización, ligada al usuario y al contenido normalizado; la misma operación confirmada devuelve nuevamente 204, sin crear más registros ni alterar saldos. Un contenido distinto con la misma clave devuelve 409. La reserva de clave, todos los apuntes y el saldo se confirman juntos; los errores revierten todo. El nuevo endpoint `POST /api/admin/inventory/movements/idempotent` exige la clave y es el usado por el frontend; un backend antiguo no reconoce la ruta y no registra el movimiento. Los clientes anteriores sin clave siguen funcionando por `/movements` pero no reciben esta garantía. No se alteran movimientos históricos.

`/api/admin/equipment` registra series y entregas. `/api/phone/equipment` permite al conductor consultar sus entregas y confirmar recepción y devolución con condición, notas y evidencia opcional JPEG/PNG. Las fotos se normalizan y solo se descargan autenticadas, sin caché. Los equipos devueltos como dañados permanecen fuera del stock disponible. La V35 añade `POST /api/admin/equipment/{id}/recover`: el administrador registra una devolución física con condición y motivo, incluso si la cuenta está desactivada o no confirmó recepción. Conserva los hechos anteriores, registra actor, motivo y auditoría, no reactiva al conductor y permite repetir exactamente la misma operación sin duplicar movimientos. Una devolución dañada no repone stock.

`/api/admin/purchasing` registra proveedores, pedidos de un artículo no serializado con precio unitario EUR y fecha prevista, y entregas parciales con una clave UUID estable por confirmación.

**Pedidos paginados (V34):** `GET /api/admin/purchasing/orders/page` acepta `status=all|pending|received`, `supplierId`, fechas previstas inclusivas `from`/`to` (ISO), `search` literal sin distinguir mayúsculas por SKU, artículo, proveedor, destino o número exacto `#123`, `limit=1..100` (25) y cursor exclusivo `beforeId`. Devuelve `{items,nextBeforeId,totalCount,pendingCount,receivedCount}`; los contadores por estado consideran los demás filtros y no dependen de la página. Orden por ID descendente y lectura consistente por organización. V34 añade índices sin modificar pedidos o recepciones anteriores. Se conserva el listado antiguo limitado para compatibilidad.

No envía pedidos ni efectúa pagos. `/api/admin/alerts/inventory` consulta y reconoce alertas por existencias bajas. La reconciliación programada cierra el incidente al alcanzar el mínimo.

El consumo desde una ubicación de vehículo conserva su coste medio ponderado si hay una valoración conocida. Los consumos sin precio se presentan como no valorados y no se agregan automáticamente a los costes de viaje.

### Identidad del teléfono GPS (V20)

El inicio de sesión devuelve `organizationId` y `accountId` como texto. Driver GPS usa `/api/phone/trackers/{browser}`. La API comprueba propietario, organización, navegador y revocación en registro, posiciones, señales, heartbeat e inicio de viaje; no se autoriza el envío por presentar un ID de dispositivo. El correo sigue siendo el inicio de sesión, no la identidad del GPS.
Un dispositivo anterior conserva su ID de Traccar cuando se presenta el navegador anterior y el historial de vínculos confirma un único propietario, con la cuenta actual. No se reasignan posiciones ni vínculos históricos. Si no puede confirmarse el dispositivo, se registra uno nuevo sin reemplazar el que esté asignado al vehículo. El administrador puede revocar el anterior desde **Administration → Devices** tras comprobarlo.
**Revoke tracker** cierra el vínculo actual y bloquea la telemetría de esa inscripción sin borrar posiciones ni impedir el cierre de una jornada del titular. El registro queda revocado: volver a iniciar sesión no lo reactiva. Para sustituirlo, usar otro perfil de navegador o teléfono tras verificar que no queden datos que deba conservar el original.

### Revocación de sesiones (V21)

Cambiar la contraseña, cambiar el correo o el rol, desactivar una cuenta o revocar
sus sesiones invalida los tokens anteriores. Reactivar la cuenta no los recupera.
Un ADMIN puede usar `POST /api/admin/users/{id}/revoke-sessions` para su organización
(204); queda auditado y no modifica las credenciales ni las asignaciones GPS.
HTTP comprueba la versión en cada petición autenticada y el canal en vivo cierra
la sesión anterior con código 1008 en su próxima validación (cada 3,5 s).
Los tokens anteriores a V21 se aceptan como versión inicial hasta la primera
revocación o su vencimiento. No se amplía la vigencia de una hora.

### Edición concurrente de cuentas (V40)

`GET /api/admin/users` incluye `account_revision` (entero inicialmente 0).
Para editar una cuenta existente, `PUT /api/admin/users/{id}` requiere
`accountRevision` de la ficha que se abrió para editar; el alta con `new` no lo
requiere. Una revisión ausente o inválida devuelve 400; una revisión anterior
devuelve **409** antes de cambiar datos, sesiones, vínculos GPS o auditoría.
El servidor bloquea la fila por organización durante la validación y exige la
misma revisión en el UPDATE. No reutilices automáticamente la revisión nueva
con los campos de un formulario anterior: consultá la ficha y revisá los cambios.
Se conserva 404 para cuentas inexistentes o de otra organización y la
protección existente frente a cambios de rol/correo/desactivación propios.

`DELETE /api/admin/users/{id}?accountRevision=N` exige la misma revisión de la
cuenta revisada y confirmada. Una revisión ausente o inválida devuelve 400;
una versión obsoleta devuelve 409 y no borra ni registra la acción. La fila
se bloquea y se comprueba por organización antes de eliminar. Se conserva 404
para cuentas inexistentes, ajenas o la propia. No se altera el contrato de
borrado de otros recursos, ni se agrega una migración.

La migración V40 es aditiva: conserva los usuarios, credenciales, roles y
versiones de sesión existentes. Un trigger incrementa la revisión de edición
también para revocaciones explícitas y cambios desde otros escritores de
cuenta, sin modificar la lógica de V21; una edición sólo del nombre no invalida
los tokens. Los cambios de fotos no incrementan esta revisión. Desplegá el
backend/migración antes del frontend y recargá clientes antiguos (un PUT de
edición sin revisión ya no puede guardar).

Regresión HTTP con dos administradores reales de prueba, JWT y actualización
V39 → V40 en PostgreSQL/PostGIS descartable:
`FLEET_ACCOUNT_TEST_JDBC_URL=jdbc:postgresql://127.0.0.1:5432/test FLEET_ACCOUNT_TEST_PGUSER=postgres FLEET_ACCOUNT_TEST_PGPASSWORD=... mvn -Dtest=AccountRevisionHttpTest test`.
El test crea y elimina su esquema aislado; requiere permisos de migración y
PostGIS disponible. Nunca utilizar bases de datos reales.

### Arranque seguro y alta nominal (V22)

El modo predeterminado es `production`: no genera usuarios de demo, bloquea sus
correos en HTTP y WebSocket y rechaza contraseñas y secretos de ejemplo conocidos.
`FLEET_DEPLOYMENT_MODE=demo` habilita los usuarios sintéticos en un entorno
aislado y se rechaza en Railway production. Las filas de organización y flota
iniciales no conceden acceso; las necesitan los datos existentes y el simulador.
El alta opcional del ADMIN nominal usa las dos variables de
[bootstrap](../docs/DEPLOYMENT_SECURITY.md#arranque-de-una-base-nueva-sin-administrador).
La cuenta y el marcador se confirman juntos: no se restaura ni modifica una
cuenta por volver a arrancar. No se eliminan cuentas existentes ni sus asignaciones.

### Aislamiento de eventos GPS (V23)

La entrada de Traccar valida coordenadas, tiempo con zona horaria, secuencia
entera y números finitos antes de encolar. Se preserva la fecha de captura en UTC,
la fecha de recepción y el mensaje original para diagnóstico y trazas del
simulador. Se acepta una secuencia entera representada como `25.0`.
Una posición inválida de un dispositivo conocido queda apartada con un motivo
estable y no genera confirmación. Un evento corregido necesita un ID nuevo.
El consumidor trata cada posición en su propia transacción; PostgreSQL conserva
los intentos y la próxima ejecución, con espera creciente de 2 s a 5 min ante
fallos de persistencia. Redis es solo un aviso, no contiene el estado de reintento.
Las confirmaciones exigen una posición persistida; las repeticiones no la duplican.
Un ADMIN puede consultar hasta 100 diagnósticos de su organización en
`GET /api/admin/telemetry/diagnostics`, sin coordenadas ni cuerpos originales.

La recepción HTTP de Traccar no es una confirmación de persistencia. El
simulador usa `/internal/acks` para posiciones persistidas y
`/internal/rejections` para retirar de su cola solo los rechazos ya archivados.

### Visitas en la eficiencia del viaje

El historial de administrador y conductor incluye `efficiency.visits`: `planned`, `visited` (confirmadas), `skipped` y `pending`. Los cuatro valores salen de las filas de `trip_stops` del viaje autorizado, no de las notas ni del GPS. Sin filas estructuradas, `visits` y el campo de compatibilidad `plannedStops` devuelven `null`; el esquema no permite distinguir los viajes antiguos sin detalle de los viajes con un plan de visitas vacío. `observedStops` sigue representando solo detenciones detectadas por GPS y es `null` si no hay intervalos utilizables.

### Jornadas declaradas, revisadas y pagadas

FleetTrack conserva el horario declarado en el historial incluso cuando un administrador corrige una jornada. Una jornada cerrada requiere una acción explícita en `POST /api/admin/work-hours/{id}/review` antes de registrar un pago ya realizado con `POST /api/admin/work-hours/{id}/payment`. Revisar no autoriza ni inicia pagos. El registro conserva fecha, actor y referencia; la misma referencia puede reenviarse sin crear otro pago. Corregir invalida una revisión anterior y las jornadas con pago registrado no se editan desde esta pantalla. No se revisan jornadas abiertas, futuras o solapadas. El panel señala permiso GPS denegado, cierres recibidos más de 15 minutos tarde y jornadas declaradas de más de 16 horas sin descontarlas automáticamente.

En eficiencia, el coste imputado al viaje sigue usando el solapamiento de jornadas cerradas, no horas de nómina. La preparación y la espera fuera del viaje no se imputan a ese coste, pero se mantienen en el total de la jornada.

### Velocidad y clasificación de intervalos

Una velocidad ausente no equivale a una medida de 0 km/h. Driver GPS envía `fleetSpeedMeasured` a Traccar y el consumidor registra el indicador. Historial y eficiencia comparten una clasificación por intervalo: detenido (ambos extremos ≤3 km/h), en movimiento (ambos >3), transición (solo uno >3) o desconocido si falta la velocidad o hay un hueco. Los duplicados no aportan tiempo. Los intervalos de movimiento y transición aportan distancia; una velocidad ausente conserva la posición y no inventa una detención ni un hueco de señal. El coste por km no se calcula con distancia parcial. Un cero histórico de un teléfono sin indicador se trata como desconocido.

### Lectura paginada de jornadas

`GET /api/{admin|phone}/work-hours/page` devuelve `items` y `next` usando una sola consulta de negocio. El límite es 25 por defecto (máximo 100); para seguir, usar `next.startedAt` como `beforeAt` y `next.id` como `beforeId`. El par fecha e identificador conserva el orden incluso si dos jornadas empiezan en el mismo instante. Los detalles de interrupciones y correcciones se requieren por separado en `GET /api/{admin|phone}/work-hours/{id}/details`, con verificación de organización y de propietario para conductores. El endpoint anterior `GET /work-hours` conserva la lista completa de hasta 200 jornadas por compatibilidad y agrupa los detalles en dos consultas adicionales, en lugar de consultar cada jornada.

### Actualizaciones del panel en vivo

`/ws` autentica administradores y anuncia `ready` al establecer o recuperar
la conexión. Emite avisos `change` agrupados por organización y por ciclo
solo si hay revisiones nuevas en la base. El aviso contiene temas afectados
y, para el historial, los dispositivos cuando se conoce el alcance. No
contiene posiciones ni resultados. Las sesiones siguen verificándose por
lote cada 3,5 s y se invalidan cuando caducan o se revocan. Un ping del
protocolo mantiene viva la conexión inactiva.

El lector de revisiones nunca escribe al socket: cada sesión admitida tiene un
buzón propio con como máximo una escritura en curso, un `ready` inicial, una
invalidación pendiente y un ping reemplazable. Las invalidaciones pendientes
unen temas y dispositivos; si el alcance de historial es desconocido, supera
100 IDs o incluye un identificador de más de 256 caracteres, se envía
`devices:null` para invalidar el historial completo. No se pierde un aviso
pendiente ni se acumula un historial de eventos. `ready` siempre precede a
`change`; las lecturas REST siguen siendo la fuente de verdad.

Las escrituras y los cierres se ejecutan por sesión en hilos virtuales de Java 21,
sin I/O bajo el bloqueo del buzón. Se mantienen 250 plazas para sesiones
autenticadas (incluidas las que cierran con una escritura en curso), separadas
de 32 conexiones pendientes de autenticar. Solo se permiten 8 pendientes por
par TCP; el proxy inverso comparte su cuota, no se confía en cabeceras
`Forwarded` ni `X-Forwarded-For` del cliente. El handshake limita a 30 intentos
por par y 120 globales por ventana de 10 s (HTTP 429); la comprobación de cuenta
admite hasta 4 intentos simultáneos y uno por conexión. Las conexiones sin
autenticar tienen un plazo de 4 s independiente del lector de revisiones;
las que agotan una cuota después del upgrade reciben 1013. Una validación
en curso conserva su plaza hasta terminar incluso si el socket ya cerró.
Los intentos no autenticados no ocupan las plazas de administradores
verificados; una inundación distribuida puede hacer esperar brevemente a
nuevos clientes mientras se libera la cola pendiente. El [timeout nativo de
Tomcat](https://tomcat.apache.org/tomcat-10.1-doc/web-socket-howto.html) limita
cada escritura bloqueante (incluido el ping) a 2 s y acorta el cierre a 2 s.
Ante un fallo de transporte solo se cierra esa sesión (1011), el navegador
vuelve a conectar y `ready` provoca la resincronización REST existente. La
revocación o expiración descarta todo lo pendiente y cierra con 1008; una trama
que ya entró al transporte no puede recuperarse. No cambia el contrato JSON,
la autenticación, las rutas REST ni el esquema de base de datos.

`LiveUpdatesTest` comprueba el aislamiento de una escritura y un cierre
bloqueados, la unión de alcances, la revocación, el límite de admisión, los
fallos de transporte/handshake y la configuración del timeout. También verifica
saturación de ambos grupos, límites por par y global, y expiración independiente
de conexiones pendientes y de autenticaciones lentas.
`LiveUpdatesHttpIntegrationTest` usa Tomcat real con autenticación y revisiones
sintéticas para validar el protocolo, alcance de organización y reconexión.

**Paginación de alertas (V30).** Los endpoints existentes `GET /api/admin/alerts` y `GET /api/admin/alerts/inventory` se conservan para clientes antiguos. Los nuevos endpoints `/page` de ambos admiten `status=all|open|closed`, `limit=1..100` (25 por defecto) y un cursor compuesto `beforeAt` + `beforeId`. Devuelven `{items,next,openCount}`: el filtro es anterior al límite, el orden cronológico descendente con UUID desempata sin truncar fechas y el total de abiertas es independiente del filtro y de la página. Ambos resultados comparten una lectura consistente y se limitan a la organización autenticada. V30 agrega índices de paginación sin cambiar registros históricos.

**Historial de inventario paginado (V32).** `GET /api/admin/inventory/movements/page` admite `locationId` opcional, `limit=1..100` (25 por defecto) y `beforeId` exclusivo. Devuelve `{items,nextBeforeId}`, con cursor decimal en texto y `null` al final. Aplica la organización del administrador y la ubicación antes del límite; el orden es por ID descendente, incluso con fechas empatadas. Una ubicación ajena no devuelve registros. V32 agrega un índice sin reescribir datos. El snapshot anterior conserva sus 100 movimientos por defecto; `includeMovements=false` evita esa consulta redundante para la UI paginada.

### Cierre de viajes con paradas localizadas (V36)

`POST /api/phone/trips/{id}/arrive` bloquea la fila del viaje antes de comprobar paradas localizadas pendientes y responde 409 hasta confirmarlas u omitirlas con motivo. Los reintentos no cambian la fecha de llegada; una resolución idéntica confirmada también se reconoce después de llegar. En viajes históricos cerrados con paradas sin resolver, `POST /api/admin/trips/{id}/stops/{ordinal}/administrative-omission` registra una explicación, actor y fecha independientes en V36. Conserva el resultado original y no cuenta como visita confirmada ni altera estadísticas de evidencia al cierre. El itinerario de texto libre no genera paradas verificables.

### Ficha técnica individual de vehículos (V37)

Las rutas administrativas `/api/admin/vehicles/{vehicle}/profile` están
limitadas al vehículo y organización del administrador. La ficha incluye
matrícula, marca, modelo, flota y conductor, año, VIN/chasis, combustible,
transmisión, motor, notas y consumo configurado en **L/h** (no consumo real).
El PUT `/technical` usa una revisión para evitar sobrescribir cambios ajenos.

`/statistics` compara día, semana desde el lunes y mes en Europe/Dublin
contra la misma duración de calendario local del período anterior (se limita
si el mes anterior es más corto). Solo suma distancias geodésicas entre fixes
reales confirmados o recuperados, atribuidos al vehículo en el instante de
captura usando `vehicle_device_periods`. Excluye saltos de dispositivos,
observaciones simultáneas ambiguas, tiempos duplicados, huecos de más de 30 s,
pérdida explícita de GPS y tramos sin velocidad medida/conocida; dos puntos
detenidos aportan cero. No se utilizan estimaciones, geometría planificada ni
extrapolación en límites. Se informa cobertura observada, intervalos
clasificados/descartados y presencia de GPS simulado. Cero con evidencia no
equivale a falta de evidencia; porcentaje indefinido si la base es cero.
No es un odómetro ni prueba de kilometraje completo.

`/odometer/{uuid}`, `/parts/{uuid}` y `/maintenance/{planId}/complete/{uuid}`
registran historial con actor y fecha de persistencia, preservando la intención
ante reintentos concurrentes o respuesta perdida. Las instalaciones no
descuentan stock automáticamente. Las lecturas de odómetro son explícitamente
confirmadas, no decrecen y no admiten fechas futuras. Los planes se crean y
editan con `/maintenance/{uuid}` y revisión; admiten intervalos y vencimientos
por fecha y/o km, desactivación sin borrar historial y finalización con una
nota y una lectura confirmada del día de servicio para planes por kilometraje.
La finalización avanza ambos umbrales configurados y registra el valor usado.
Si el último odómetro está ausente/desactualizado y por debajo del umbral,
el estado de kilometraje permanece desconocido. Las rutas de historial
`/odometer`, `/parts`, `/maintenance-history` paginan de a 25.
Los registros preservan sus vehículos; la limpieza de simulación también
protege activos con ficha técnica, odómetro, instalaciones o mantenimiento.

### Interrupted trips
An administrator may explicitly interrupt the current version of an active trip using
`POST /api/admin/trips/{id}/interrupt` with a nonblank reason (1–500 chars). V38 preserves
the departure, GPS evidence bounded by interruption time, and pending stops; no arrival
or equipment return is invented. The audited interruption frees the driver/vehicle active
trip slots, including when the driver has been disabled. Identical actor/version/reason
retries are safe; other stale or conflicting requests return 409.

### Dispatch document compliance (V39)
Each organization independently sets expired and unknown/missing document handling to OFF,
WARN or BLOCK. Defaults OFF; dates are UTC calendar dates, valid through their expiry day.
The preflight and assignment/reassignment use the later of current date and planned
arrival. All recorded driver LICENSE and vehicle PERMIT/DOCUMENT records are evaluated;
missing record or expiry is unknown, not expired. WARN requires a matching review
acknowledgement; BLOCK rejects server-side. Organization locks serialize policy and record
edits with dispatch; no document file content is accessed. This is a dispatch-time check,
not evidence of document authenticity or a replacement for operational follow-up.


## MyAdmin Cloud · telemetría operativa opt-in

El colector controla la frecuencia de `GET /internal/telemetry` mediante HTTPS en
el host frontend existente. Se publica exclusivamente esa ruta a través de
Nginx; el backend, Traccar, Redis y demás rutas internas siguen privados.
No hay agente push, llamada al colector, sondeo agregado añadido, tarea nueva
ni consulta SQL de telemetría. Se activa solo en el backend con variables secretas:

| Variable | Uso |
| --- | --- |
| `MYADMIN_TELEMETRY_ENABLED` | `true` para activar (por defecto 404) |
| `MYADMIN_TELEMETRY_READ_TOKEN` | Bearer aleatorio independiente, 32–256 caracteres alfanuméricos, _ y -; jamás igual a claves Fleet/Traccar/DB ni en frontend |
| `MYADMIN_TELEMETRY_ENVIRONMENT` | production (por defecto), test, development |
| `MYADMIN_TELEMETRY_VERSION` | Versión publicada o unknown |
| `RAILWAY_GIT_COMMIT_SHA` | SHA de despliegue o unknown |
| `MYADMIN_TELEMETRY_LATENCY_WINDOW_SECONDS` | 60 por defecto; 30–3600 |

`TelemetryReadFilter` autentica la solicitud máquina antes de JWT, con comparación
constante de hashes, independiente de las claves de negocio. 404 si está
deshabilitado/método o query no permitidos, 401 sin token, JSON 200 no-store con
token válido. Ningún JWT, clave de GPS, cookie o cabecera de usuario autoriza
telemetría. El colector usa exclusivamente `Authorization: Bearer <secret>`.
No hay cambios a los permisos de negocio ni de organización.

`MyAdminTelemetry` produce `schema_version:1`, aplicación fleettrack,
servicio backend, `batch_id` UUID por lectura, `instance_id` UUID por proceso,
`counter_mode:"cumulative"`, `captured_at` UTC en milisegundos, versión/commit,
`interval_seconds` ventana de latencia. Contadores acumulados se restan solo
entre lecturas de la misma instancia; nunca se reinician al consultar.
`requests_total`, `errors_total`, `requests_4xx`, `requests_5xx` cuentan
respuestas API, health e internas existentes (excluyen la propia consulta).
Las rutas registradas son plantillas explícitas, no URLs reales; rutas de
teléfono y cualquier patrón no permitido cuentan únicamente en el agregado.
Los percentiles p50/p95/p99 son límites superiores de histograma aproximado,
ventana con resolución 10s; se omiten cuando no hay muestras recientes o p99
supera 600.000ms. `uptime_seconds`, `memory_bytes` (heap), `threads`,
`db_connections_active` y `db_connections_max` (MXBean Hikari) son gauges,
no contadores. El pool no implica estado saludable.

`gps_positions_received` cuenta nuevas entradas únicas durables del inbox
confirmadas tras commit, incluidas las que se ponen en cuarentena al recibir.
`gps_positions_discarded` cuenta nuevas cuarentenas al recibir y transiciones
terminales de entradas antiguas al procesar; puede exceder received en una
instancia por pendientes de una anterior. Reintentos idempotentes, rollback,
reenvíos sin identidad de evento o generación descartada antes del inbox no
se contabilizan. No equivale a puntos válidos persistidos ni estima posiciones
perdidas. Las transacciones, deduplicación, confirmación y reintentos GPS no
cambian. Dependencias db y redis reflejan observaciones recientes de las
operaciones de drenaje existentes, unknown sin evidencia; no se consulta
Traccar ni reconstrucción, ni se añaden consultas de viajes/vehículos activos.
No se exportan coordenadas, dispositivos, IDs de conductor, vehículo, cuenta u
organización, fotos, trayectos, direcciones, URLs reales, headers o cuerpos.
Los agregados de servicio viven en memoria y se pierden al reiniciar.
