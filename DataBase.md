# Base de datos de FleetTrack

FleetTrack usa **PostgreSQL 16 con PostGIS** para guardar la flota, las posiciones GPS y el historial de reconstrucciones. En Railway, el servicio privado `postgres` aloja la base `fleettrack` en un volumen persistente. Spring Boot consulta y escribe los datos mediante JDBC. Flyway aplica las migraciones al arrancar.

## Entidades y relaciones

| Tabla | Qué guarda | Clave o relación principal |
| --- | --- | --- |
| `organizations` | Organizaciones que administran sus flotas | `id` |
| `users` | Cuentas, correo único, hash de contraseña y rol `ADMIN`, `OPERATOR` o `DRIVER` | Cada usuario pertenece a una organización |
| `fleets` | Agrupaciones de vehículos | `(organization_id, id)` |
| `drivers` | Fichas de conductores para asignación a vehículos | `(organization_id, id)`. La ficha de conductor y la cuenta con rol `DRIVER` son entidades independientes |
| `vehicles` | Vehículos y equipos que aparecen en el panel | `(organization_id, id)`. La flota y el conductor son opcionales y deben pertenecer a la misma organización |
| `devices` | Identificadores de dispositivos GPS y su asignación | `id` global. Cada dispositivo pertenece a un vehículo y cada vehículo admite hasta un dispositivo |
| `telemetry_inbox` | Mensajes recibidos de Traccar en JSONB, hora de entrada y marca de procesamiento | `(device_id, event_id)` |
| `gps_positions` | Mediciones GPS reales con secuencia, horas, coordenadas, velocidad, rumbo, precisión, altitud y procedencia | `(device_id, event_id)`. La procedencia indica si la lectura fue confirmada o recuperada |
| `signal_events` | Cambios de estado de la señal GPS registrados en el tiempo | `(device_id, event_id)` |
| `device_heartbeat` | Última comunicación del dispositivo y estado de sincronización | Una fila por `device_id` |
| `reconstruction_attempts` | Intervalos con datos faltantes, estado del intento y resultado estimado en JSONB | Cada fila pertenece a un dispositivo. Puede haber varias versiones históricas y como máximo una activa por intervalo |
| `simulation_settings` | Estado y parámetros del simulador en JSONB | Una fila por organización |
| `audit_logs` | Actor, acción y hora de operaciones administrativas y de simulación | Cada fila pertenece a una organización |
| `trips` | Plan, paradas ordenadas, instrucciones, horarios previstos y marcas de salida y llegada | Referencia al vehículo, a la cuenta del conductor y, tras iniciar, al dispositivo GPS de la misma organización |

```mermaid
erDiagram
    ORGANIZATIONS ||--o{ USERS : agrupa
    ORGANIZATIONS ||--o{ FLEETS : administra
    ORGANIZATIONS ||--o{ DRIVERS : registra
    ORGANIZATIONS ||--o{ VEHICLES : posee
    ORGANIZATIONS ||--o{ DEVICES : posee
    ORGANIZATIONS ||--o| SIMULATION_SETTINGS : configura
    ORGANIZATIONS ||--o{ AUDIT_LOGS : registra
    FLEETS o|--o{ VEHICLES : agrupa
    DRIVERS o|--o{ VEHICLES : se_asigna
    VEHICLES ||--o| DEVICES : tiene
    VEHICLES ||--o{ TRIPS : realiza
    USERS ||--o{ TRIPS : conduce
    DEVICES o|--o{ TRIPS : reporta
    DEVICES ||--o{ TELEMETRY_INBOX : envia
    DEVICES ||--o{ GPS_POSITIONS : genera
    DEVICES ||--o{ SIGNAL_EVENTS : reporta
    DEVICES ||--o| DEVICE_HEARTBEAT : actualiza
    DEVICES ||--o{ RECONSTRUCTION_ATTEMPTS : acumula
```

Las claves compuestas y las referencias de vehículos, flotas, conductores y dispositivos mantienen las asignaciones dentro de su organización. El backend usa la organización de la sesión para filtrar el acceso al panel y al historial.

## Flujo de una posición GPS

```mermaid
flowchart TD
    A["Teléfono del conductor<br/>Cola del navegador"] --> B["API móvil de Spring Boot"]
    B --> C["Traccar por OsmAnd"]
    S["Simulador<br/>Cola SQLite"] --> C
    C -->|"Reenvío JSON"| D["PostgreSQL<br/>telemetry_inbox"]
    D -->|"Notificación de trabajo"| E["Redis Streams"]
    E --> F["Procesador de Spring Boot"]
    D -->|"Revisión de mensajes pendientes"| F
    F -->|"Escritura y marca en una transacción"| G["PostgreSQL + PostGIS<br/>gps_positions"]
    G -->|"Confirmación después de guardar"| B
    B -->|"El móvil retira la lectura de la cola"| A
    G --> H["API de seguimiento<br/>Última posición e historial"]
    H --> I["Dashboard<br/>Marcadores y rutas"]
    G --> J["Detección de huecos"]
    K["signal_events y device_heartbeat"] --> J
    J --> L["FastAPI + LeuvenMapMatching"]
    L --> M["PostgreSQL<br/>reconstruction_attempts"]
    M --> H
```

1. El teléfono conserva cada lectura en el navegador hasta recibir una confirmación. Spring Boot valida el dispositivo y envía la lectura a Traccar por OsmAnd. El simulador usa SQLite para sus envíos pendientes y consulta su confirmación al backend.
2. Traccar reenvía el evento y el backend lo guarda en `telemetry_inbox`. Redis Streams avisa al procesador. Si Redis falla, el procesador también puede revisar directamente las filas pendientes de PostgreSQL.
3. El procesador inserta la medición en `gps_positions` y marca el mensaje procesado en la misma transacción. Reenviar el mismo evento conserva una sola fila por dispositivo e identificador de evento. `recorded_at` indica cuándo se capturó la posición y `received_at` cuándo FleetTrack recibió el mensaje.
4. El panel calcula la última posición a partir del historial. Al elegir un dispositivo, carga las posiciones ordenadas por fecha y dibuja su ruta. **Trip history** permite filtrar el período.
5. Si hay un hueco de señal y existen posiciones para delimitarlo, el backend solicita una estimación a FastAPI. Guarda el resultado en `reconstruction_attempts`, separado de las mediciones. Puede quedar como `UNKNOWN` si la evidencia es insuficiente. Una lectura real tardía puede invalidar un intento y marcarlo como `SUPERSEDED`.

## Geometría, índices y consultas

- `gps_positions.point` usa `geometry(Point, 4326)`. PostGIS guarda la longitud como X y la latitud como Y.
- `gps_by_time` acelera la consulta de la última posición y del historial por dispositivo. `gps_by_area` es un índice espacial GiST sobre la geometría.
- `signal_by_time` acelera la lectura del estado GPS. El índice parcial `telemetry_pending` facilita encontrar mensajes sin procesar. Otro índice parcial garantiza un único intento activo por dispositivo e intervalo.
- El historial se construye a partir de las posiciones y los intentos de reconstrucción asociados al dispositivo.

Ejemplo de consulta de lectura para las últimas posiciones de un dispositivo en DBeaver. Sustituye el valor de ejemplo por el identificador registrado.

```sql
SELECT recorded_at,
       ST_Y(point) AS latitude,
       ST_X(point) AS longitude,
       speed_kmh,
       provenance
FROM public.gps_positions
WHERE device_id = 'phone-ID'
ORDER BY recorded_at DESC, sequence DESC
LIMIT 100;
```

## Migraciones

- [V1](backend/src/main/resources/db/migration/V1__fleettrack.sql) crea las tablas, activa PostGIS y añade los índices.
- [V2](backend/src/main/resources/db/migration/V2__driver_role.sql) incorpora el rol `DRIVER` y migra la cuenta de administración inicial.
- [V3](backend/src/main/resources/db/migration/V3__retire_simulator_demo_data.sql) detiene la simulación existente y retira sus vehículos y registros identificados. Los dispositivos de teléfono conservan sus datos.
- [V4](backend/src/main/resources/db/migration/V4__trip_assignments.sql) incorpora la planificación de viajes y limita a uno los viajes activos por conductor y por vehículo.

Ver también [ARCHITECTURE.md](ARCHITECTURE.md) para los contratos entre servicios y [README.md](README.md) para la ejecución local.
