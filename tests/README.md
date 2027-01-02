# Prueba de integración GPS

[phone_gps.py](integration/phone_gps.py) recorre la API desde el registro del teléfono hasta el historial de la flota. Valida ambos roles, envía posiciones de ejemplo, espera su confirmación y comprueba la deduplicación y el orden del recorrido.

```mermaid
flowchart LR
    A["Sesiones DRIVER y ADMIN"] --> B["Validación de permisos"]
    B --> C["Registro y envío de puntos"]
    C --> D["Confirmación y reenvío"]
    D --> E["Consulta del historial como ADMIN"]
```

Con los servicios locales iniciados, ejecuta desde la raíz:

```sh
python tests/integration/phone_gps.py
```

La [definición de CI](../.github/workflows/ci.yml) levanta los contenedores, carga una [segunda organización de prueba](integration/trip_organizations.sql) y recoge los logs en caso de fallo. La prueba registra un dispositivo, escribe posiciones y comprueba la asignación y el ciclo de un viaje. Con `FLEET_TEST_CROSS_ORG=1` comprueba también el aislamiento entre organizaciones. Usa un entorno local o de CI para estas comprobaciones.


`python3 tests/integration/fleet_records.py` verifica la ficha, los archivos, las asignaciones y los permisos.
Ejecuta contra un entorno de prueba. Con `FLEET_TEST_CROSS_ORG=1` y la segunda organización cargada, también comprueba que otro administrador no puede leer ni modificar los registros.

`python3 tests/integration/trip_efficiency.py` verifica las comparaciones de viajes, las jornadas solapadas, la separación de costes, el avance y los permisos.
Carga antes `tests/integration/trip_organizations.sql` y `tests/integration/trip_efficiency.sql` en la base de pruebas; CI lo realiza automáticamente. No ejecutes estas semillas en producción.
Los casos verifican dos de tres visitas confirmadas sin notas y con una detención GPS independiente, una visita pendiente sin GPS, viajes antiguos sin detalle y permisos de administrador y conductor. Ejecuta `npm run test:trip-efficiency` en `frontend/` para probar cómo se muestran estos casos.

## Recuperación móvil

`cd frontend && npm run test:phone` prueba IndexedDB, recarga, nueva sesión, reintentos, borrado tras confirmación y caché offline del shell con dobles de navegador y red. `python3 tests/integration/phone_recovery.py` verifica señales GPS idempotentes, conectividad independiente, aislamiento y reintentos de cierre de jornada en el backend. CI ejecuta ambas suites en el entorno de pruebas.

Validación física pendiente: carga `/driver` online en un móvil de prueba, abre una jornada sintética, corta Internet con la pantalla activa y captura varias lecturas. Recarga sin conexión y finaliza la jornada, luego reconecta y comprueba que las lecturas y la hora original de cierre aparecen una sola vez. En una segunda prueba corta el GPS sin cortar Internet: debe quedar un hueco, no un trayecto medido. No uses ubicaciones sensibles ni jornadas reales.

## Temas de la interfaz

`cd frontend && npm run test:theme` comprueba la preferencia inicial, el cambio de tema en el documento y en la barra del navegador, y el contraste de texto, botones y estados en ambas paletas. `npm run test:phone` conserva la cobertura de la cola y la reapertura offline tras cambios en la vista del conductor.

## Despacho de viajes

En una base descartable con Compose, carga `tests/integration/trip_organizations.sql` y ejecuta `FLEET_TEST_CROSS_ORG=1 python3 tests/integration/trip_dispatch.py`. Usa un stack de prueba recién iniciado si compartes el entorno con otras pruebas de inicio de sesión. El escenario crea cuentas, vehículos y viajes sintéticos; no lo ejecutes sobre producción.

Dos administradores intentan reservar el mismo vehículo en intervalos cruzados, primero al crear y luego al reprogramar; debe entrar una sola solicitud y la otra debe recibir HTTP 409 con el motivo. El escenario cubre también conflicto de conductor, horarios adyacentes, versiones obsoletas, traslado a otro conductor, auditoría, cancelación, protección de viajes activos y cerrados y aislamiento por organización.

## Asignación de conductores habilitados

En `backend/`, definir `FLEET_DRIVER_TEST_JDBC_URL` con una base PostgreSQL **descartable, localhost exclusivamente** (`jdbc:postgresql://127.0.0.1:5432/postgres`), y opcionalmente `FLEET_DRIVER_TEST_PGUSER` / `FLEET_DRIVER_TEST_PGPASSWORD`. Ejecutar `mvn -Dtest=VehicleDriverAssignmentHttpTest test`. El test crea y borra un esquema sintético e inicia un servidor HTTP con JWT y transacciones reales. Verifica bloqueo de nuevas asignaciones a conductores inactivos, actualización de una asignación existente, desasignación, aislamiento de organización/roles, conservación del historial del vínculo telefónico y una asignación concurrente que espera un cambio de estado antes de validarse.
En `frontend/`, `CHROMIUM_PATH=/ruta/chromium npm run test:driver-assignment` verifica el formulario real con API sintética, selección obsoleta visible y corregible, sin desasignación implícita.

## Reproducción y calidad de rutas

- `npm run test:replay` en `frontend/`: precedencia GPS, cursor estimado, ausencia de marcador en desconocidos y capas reemplazadas.
- `docker compose exec -T reconstruction python evaluate_replay.py`: casos reproducibles y métricas de reconstrucción. La prueba falla si produce geometría en el caso ambiguo.
- En una base descartable, carga `trip_organizations.sql` y `trip_replay.sql` en PostgreSQL. Luego ejecuta lo siguiente con Compose (el backend solo expone el ingreso interno en la red privada de pruebas):

```bash
docker compose cp tests/integration/phone_gps.py simulator:/tmp/phone_gps.py
docker compose cp tests/integration/trip_replay.py simulator:/tmp/trip_replay.py
docker compose exec -T -e FLEET_TEST_URL=http://backend:8080 -e FLEET_TEST_CROSS_ORG=1 simulator python /tmp/trip_replay.py
```

La integración valida un hueco ambiguo sin geometría, inyecta una lectura ficticia tardía por el callback privado de Traccar y verifica la recuperación y el archivo de la estimación en ambos historiales. No debe apuntar a producción.

## Vínculo entre teléfono y vehículo

`tests/integration/phone_vehicle_link.py` requiere una pila desechable y acceso interno a Traccar simulado por el endpoint de ingesta del backend. Se ejecuta en CI desde el contenedor simulador, apuntando directamente a `http://backend:8080`. Verifica etiquetas, consulta sin alta, persistencia al iniciar sesión de nuevo, segundo navegador, GPS fijo, asignaciones ambiguas, concurrencia, aislamiento y lecturas antiguas que llegan tarde. Solo inyecta coordenadas sintéticas; no ejecutar contra producción.

`python3 -m unittest discover -s simulator -p test_road_trace.py` verifica el giro entre muestras y la cola durante los cortes de red/GPS. Las pruebas del grafo de reconstrucción recorren 100 semillas de Dublín y verifican sus aristas dirigidas. `npm run test:replay` cubre el avance por esquinas, la ausencia de atajos en el histórico anterior y la posición conocida durante un hueco.
El fixture `simulation_road_trace.sql` y la prueba `simulation_road_trace.py` comprueban que el historial devuelve el trazo vial de una muestra sintética pasada por la bandeja de telemetría y conserva las lecturas anteriores sin esa geometría.

Para verificar la baja y el aislamiento, en un entorno descartable y con el worker del simulador detenido, ejecutar `FLEET_TEST_SIMULATION_CLEANUP=1 python3 tests/integration/simulation_cleanup.py`. Usa las URLs internas y credenciales de los demás tests de integración. Comprueba rutas borradas y protegidas, baja individual y total, rechazo por organización, confirmación y descarte de una muestra atrasada al recrear un ID. `python3 -m unittest discover -s simulator -p 'test_*.py'` también comprueba la limpieza selectiva de SQLite y Traccar simulado.

### Paradas y ETA (base desechable)

Sobre un backend local y una base descartable recién migrada (V36), con `PGHOST`, `PGPORT`, `PGUSER` y `PGDATABASE` apuntando sólo a esa base, carga primero `tests/integration/trip_organizations.sql` y luego `tests/integration/trip_stops.sql` con `psql -v ON_ERROR_STOP=1 -f`. Ejecuta `python3 tests/integration/trip_stops.py` con `FLEET_TEST_URL`, `FLEET_TEST_TRIP_STOPS=1` y `FLEET_TEST_CROSS_ORG=1` configurados. En Compose puede usarse `FLEET_TEST_COMPOSE=1`. No usar datos de producción.

### Fotos de Administración

Para verificar fotos de Administración, ejecutá `tests/integration/admin_photos.py`
con `FLEET_TEST_URL` apuntando a un backend de pruebas desechable y cargá antes
`tests/integration/trip_organizations.sql`. Usa registros de demo y comprueba
creación, reemplazo, retiro, formato, tamaño y separación de roles/organizaciones.
No ejecutar en producción.

### Centro de alertas

Con Flyway V16 y `tests/integration/trip_organizations.sql` cargado, ejecutá
`FLEET_TEST_OPERATIONAL_ALERTS=1 python3 tests/integration/operational_alerts.py`
contra un backend **desechable**. Configurá `FLEET_TEST_URL` y las variables PG
para la misma base, y arrancá el backend de prueba con
`FLEET_ALERT_SCAN_MILLIS=3600000`: el escenario controla la hora del evaluador.
Comprueba una desconexión y recuperación en el mismo incidente, reconocimiento
idempotente, límites de reglas, pérdida explícita de GPS, dato tardío,
desvío breve frente a sostenido, captura obsoleta y aislamiento por organización.
Nunca se debe apuntar a producción.

## Inventario, equipos y compras

Usá una base descartable. Cargá las cuentas de prueba de otra organización y corré las tres suites contra el backend. Para compras, el cliente `psql` debe apuntar a la misma base, con las variables `PGHOST`, `PGPORT`, `PGUSER`, `PGDATABASE` y autenticación local:

```sh
docker compose exec -T postgres psql -v ON_ERROR_STOP=1 -U fleettrack -d fleettrack < tests/integration/trip_organizations.sql
FLEET_TEST_INVENTORY=1 python3 tests/integration/inventory.py
FLEET_TEST_INVENTORY=1 python3 tests/integration/inventory_idempotency.py
FLEET_TEST_INVENTORY=1 python3 tests/integration/equipment.py
FLEET_TEST_INVENTORY=1 python3 tests/integration/purchasing.py
```

Si PostgreSQL no publica un puerto en Compose, ejecutá la tercera suite con el cliente `psql` dentro de la red de pruebas o contra una instalación local aislada. Las pruebas cubren transferencias 10→7+3, rechazo de sobregiro concurrente, permisos, evidencia privada, exclusión de equipos dañados y recepción repetida de 6 de 10 sin aumentar dos veces el inventario.

### Identidad del teléfono (V20)

`npm run test:phone` comprueba que la clave estable conserva la cola tras un cambio de correo, que las cuentas y organizaciones mantienen colas separadas y que los registros antiguos permanecen intactos sin enviarse.
En una pila de prueba descartable, ejecutá `python3 tests/integration/phone_identity.py`. Verifica registro y vínculo estable después de un cambio de correo, nueva cuenta aislada, confirmación idempotente y revocación sin pérdida de historial. Cargá `tests/integration/trip_organizations.sql` y definí `FLEET_TEST_CROSS_ORG=1` para incluir el control de otro administrador. Cargá también `tests/integration/phone_identity_legacy.sql` y activá `FLEET_TEST_LEGACY_TRACKER=1` para comprobar una adopción verificada del ID histórico. No ejecutar contra producción.

### Revocación de sesiones (V21)

En un entorno descartable con Node 22+, corré:

```sh
FLEET_TEST_URL=http://localhost:3000 node tests/integration/session_revocation.mjs
```

La prueba crea usuarios sintéticos. Con `tests/integration/trip_organizations.sql`
cargado, activá además `FLEET_TEST_CROSS_ORG=1`. Comprueba revocación manual,
desactivación y reactivación, cambio de contraseña, HTTP 401, cierre del WebSocket
con código 1008 y un nuevo inicio de sesión válido. El test `npm run test:phone`
verifica que la cola sobreviva al 401 y solo se recupere con la misma cuenta.

### Cuentas de demo y alta nominal (V22)

`mvn -f backend/pom.xml test` comprueba la política de arranque. En un
anfitrión Linux con Docker, `bash tests/integration/account_provisioning.sh`
levanta un proyecto Compose descartable con un volumen PostGIS propio. Comprueba
arranque sin cuentas, demo explícita, creación única del administrador nominal,
rechazo de una sesión anterior de demo y que las cuentas borradas no reaparezcan.
No apunta a ningún servicio desplegado. No reemplaza un ensayo de restauración
de la copia del piloto.

### Aislamiento de eventos GPS (V23)

La integración `tests/integration/telemetry_queue.py` requiere un backend y una
base **descartables**, no producción. Activá `FLEET_TEST_TELEMETRY=1`; configurá
`FLEET_TEST_URL` con la URL directa al backend de prueba, y el entorno de `psql`
para la misma base, o `FLEET_TEST_COMPOSE=1` para usar el servicio de Compose.
En Compose, `FLEET_TEST_RESTART=1` añade un reinicio del backend al escenario.
Comprueba cuarentena sin confirmación, progreso de dos flotas, reintento de un
fallo transitorio, diagnóstico persistente y sin acceso cruzado, y deduplicación.

### Jornadas revisadas y velocidad GPS

Sobre una base local desechable y el backend en modo demo, `work_hours.py` verifica revisión y registro de pagos ya realizados, cambios que invalidan revisiones, repetición idempotente, permiso GPS y aislamiento entre organizaciones. `trip_efficiency.py` cubre movimiento, detención, transición, velocidad desconocida y hueco GPS en el mismo recorrido sintético. `telemetry_queue.py` también verifica cómo se guardan cero medido y velocidad ausente, y `npm run test:phone` prueba que una denegación de GPS persista durante un cierre offline.

Para verificar la paginación de **Work hours**, carga las semillas desechables `tests/integration/trip_organizations.sql` y `tests/integration/work_hours_paging.sql` y ejecuta `FLEET_TEST_CROSS_ORG=1 python3 tests/integration/work_hours_paging.py`. Recorre 205 jornadas sin duplicados, incluidas fechas idénticas, y prueba autorización y carga separada de detalles. El test unitario `WorkHoursQueryCountTest` comprueba una consulta de negocio por página y tres para la API de compatibilidad incluso con 200 jornadas.

Para comprobar la reconstrucción incremental sobre un entorno **desechable** en modo demo: `FLEET_TEST_INCREMENTAL_RECONSTRUCTION=1 FLEET_TEST_COMPOSE=1 python3 tests/integration/incremental_reconstruction.py`. Verifica la división del tramo con un punto tardío, la conservación del estimado, la deduplicación, el rollback, la espera por sincronización y la conciliación histórica en varias páginas.

`tests/integration/fleet_live.mjs` abre diez paneles de la misma organización
y uno de otra en un entorno desechable. Comprueba silencio en reposo,
agrupamiento, aislamiento y resincronización. En CI, el job `fleet-live`
arranca únicamente backend, PostgreSQL/PostGIS y Redis con volúmenes propios.
La [semilla](integration/fleet_live.sql) agrega solo otra organización y su
administrador sintético, sin historial ni telemetría de las demás suites.
El arranque, la semilla y la prueba se reportan como pasos distintos. Un fallo
muestra el estado y los logs de Compose; si falla la comprobación WebSocket,
también muestra los tipos de eventos por panel, sin tokens ni ubicaciones.
La prueba sigue siendo obligatoria: no se reintenta ni se ignoran mensajes en reposo.
El job `phone-gps` conserva los escenarios restantes en su propia pila.
Para reproducirlo en Linux con Docker, seguí los pasos de `fleet-live` en la
[definición de CI](../.github/workflows/ci.yml) con un nombre de proyecto nuevo,
modo demo y volúmenes descartables. No reutilices una base de otras pruebas
ni apuntes a producción.
`frontend/tests/fleet-live.test.mjs` verifica la transición local de conectividad
y la compatibilidad del protocolo.

`FLEET_TEST_TRIP_PAGING=1 FLEET_TEST_COMPOSE=1 FLEET_TEST_CROSS_ORG=1 python3 tests/integration/trip_pages.py` verifica cursores de despacho, empates, filtros, viajes activos, revisiones y aislamiento sobre una base **desechable** en modo demo. Imprime bytes sin compresión y el percentil 95 local para 360 viajes de 30 días y una ruta de 600 puntos; no es una medición de producción.

Las pruebas de jornadas comparan las claves del resumen, listado compatible, cursor, cierre e historial de correcciones. `npm run test:work-hours` verifica las rutas y payloads de la interfaz, el detalle bajo demanda y los formularios separados.

`alert-pages` en CI utiliza una base descartable con los evaluadores suspendidos temporalmente y 205 alertas abiertas y tres cerradas de cada tipo con fechas empatadas. Comprueba los filtros previos al límite, conteo independiente, navegación sin repetición, precisión del cursor, acceso de otra organización y rechazo de parámetros/rol incorrectos; se conservan los endpoints de 200 registros. `node --test tests/alert-pages.test.mjs` en frontend valida los parámetros de consulta y estados de contadores.

**Paginación del historial de inventario.** En una base descartable de demo, cargar `tests/integration/inventory_history.sql` y ejecutar `FLEET_TEST_INVENTORY_HISTORY=1 python3 tests/integration/inventory_history.py`. Verifica 58 movimientos antiguos de una ubicación ocultos por los 120 registros más nuevos de otra, fechas empatadas, límites, navegación sin repetición, nuevas escrituras durante navegación, compatibilidad del snapshot y aislamiento entre organizaciones. CI `inventory-history` crea servicios descartables; el frontend ejecuta `node --test tests/inventory-history.test.mjs`.

### Recuperación administrativa de equipos

La CI de inventario ejecuta `equipment.py` en la base descartable. Prueba recuperación con recepción pendiente y conductor desactivado, roles y organizaciones, dos reintentos concurrentes, historial, cuarentena y saldo.

### Cierre de viajes y omisiones históricas

CI `trip-stop-closeout.yml` usa una pila descartable y ejecuta `trip_stops.py` con `FLEET_TEST_TRIP_STOPS=1`. Reproduce llegada bloqueada, resolución concurrente, reintentos posteriores al cierre, aislamiento y anotaciones administrativas sin modificar los resultados originales. También verifica la estimación ETA y los límites métricos de corredor, avance y velocidad tanto a latitud de Dublín como ecuatorial mediante posiciones geodésicas sintéticas.

### Ficha técnica de vehículos (V37)

En una pila de pruebas recién migrada (nunca producción), carga
`tests/integration/trip_organizations.sql` y ejecuta
`FLEET_TEST_VEHICLE_PROFILE=1 FLEET_TEST_COMPOSE=1 FLEET_TEST_URL=http://<backend>:8080 python3 tests/integration/vehicle_profile.py`
desde el host Compose. Comprueba permisos cruzados, reintentos simultáneos,
versionado, odómetro no decreciente, repuestos sin mutación de inventario,
umbrales y finalización de servicios, historial paginado, ventanas comparables
y atribución histórica sin sumar cortes GPS. `mvn test` en backend incluye
pruebas de ventanas calendario/DST y estados de mantenimiento.

La prueba de navegador usa Chromium/Chrome local y una API sintética:
`cd frontend && npm ci && CHROMIUM_PATH=/path/to/chrome npm run test:vehicle-profile`.
Recorre la administración real, reintento de estadísticas, incertidumbre
GPS, edición de tasa, respuesta perdida/reintento de instalación tras recarga, URL individual y Atrás,
odómetro, plan y servicio, documentos y vista móvil.

The Trip stop closeout CI workflow additionally runs `integration/trip_interruption.py`
against disposable PostGIS to verify admin-only, tenant-scoped interruption, disabled
driver recovery, stale version checks, concurrent retries and pending-stop preservation.

The Dispatch document compliance workflow runs `integration/dispatch_compliance.py`
against disposable PostGIS: default OFF, tenant scope, inclusive expiry date, missing
and unknown states, warning acknowledgement, create and edit guard.


## MyAdmin Cloud · comprobaciones locales
- `mvn test` en backend verifica lectura exacta, autorización independiente,
  agregados acumulados, caducidad de latencia, y ausencia de etiquetas privadas.
- Prueba PostgreSQL opt-in: definir `FLEET_MYADMIN_TEST_JDBC_URL` con URL
  PostgreSQL **descartable, localhost exclusivamente**, `FLEET_MYADMIN_TEST_PGUSER`
  y `FLEET_MYADMIN_TEST_PGPASSWORD`; ejecutar
  `mvn -Dtest=TelemetryInboxMetricsPostgresTest test`. Crea y borra su esquema
  sintético separado; confirma commit, rollback, reintentos y cuarentenas.
- `NGINX_BINARY=/ruta/nginx python3 tests/integration/myadmin_proxy.py` verifica
  el archivo real de Nginx con servidor local sintético, ruta exacta,
  rechazo de rutas privadas/método/query, solo Bearer y límite de frecuencia.
  No contacta producción.

Las pruebas de cuentas verifican la precondición de edición y baja: el DELETE de un usuario requiere el parámetro `accountRevision` de la ficha vigente.
