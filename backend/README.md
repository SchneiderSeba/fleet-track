# Backend de FleetTrack

Spring Boot coordina la autenticación, el registro de dispositivos, la recepción de telemetría y la consulta de rutas. PostgreSQL/PostGIS guarda los datos y Flyway aplica las migraciones. Redis Streams ayuda a avisar al procesador de eventos pendientes.

| Código | Responsabilidad |
| --- | --- |
| [FleetTrack.java](src/main/java/ie/fleettrack/FleetTrack.java) | Arranque y activación de tareas programadas |
| [Auth.java](src/main/java/ie/fleettrack/Auth.java) | Inicio de sesión, verificación de contraseña, emisión y validación de JWT y permisos por rol |
| [PhoneGps.java](src/main/java/ie/fleettrack/PhoneGps.java) | Registra el teléfono en FleetTrack y Traccar, remite las lecturas por OsmAnd y consulta su confirmación |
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

- `POST /api/login` devuelve un JWT y el rol. `DRIVER` usa `/api/phone/**`. `ADMIN` y `OPERATOR` consultan la flota. La administración y los cambios de simulación requieren `ADMIN`.
- `GET /api/vehicles` devuelve vehículos y su última lectura. `GET /api/vehicles/{id}/history` acepta `from` y `to` y devuelve puntos ordenados, señales e intentos. Sin fechas usa las 24 horas anteriores al último punto. Devuelve hasta 10.000 puntos e indica si el intervalo se truncó.
- `/internal/**` usa una clave de servicio y queda fuera del proxy público. `/ws` envía avisos de refresco. El contenido de la flota se consulta por REST con los permisos de la sesión.
- `/api/admin/trips` permite crear y monitorear viajes de la organización. `/api/phone/trips` lista los viajes de la cuenta autenticada y permite registrar salida y llegada. El teléfono que inicia el viaje es la fuente de las posiciones del viaje.

Consulta el [esquema de datos](../DataBase.md), la [configuración de Compose](../docker-compose.yml) y la [prueba de integración GPS](../tests/README.md).
