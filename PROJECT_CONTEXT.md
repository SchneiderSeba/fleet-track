# FleetTrack — Project Context & Technical Specification

## 1. Project Overview

Desarrollar un MVP semiprofesional de una plataforma de gestión y seguimiento de flotas denominada **FleetTrack**.

El objetivo principal es monitorear vehículos en tiempo real y resolver los problemas asociados a la pérdida de conectividad a Internet y de señal GPS mediante almacenamiento offline, sincronización automática y reconstrucción probabilística de trayectorias.

El proyecto debe ser funcional, escalable, modular, tolerante a fallos y preparado para incorporar dispositivos GPS físicos en el futuro.

Inicialmente, todo el sistema debe poder probarse mediante vehículos simulados, sin necesidad de adquirir hardware.

## 2. Open Source Dependencies

Utilizar exclusivamente los siguientes dos proyectos como motores especializados de tracking GPS y reconstrucción de trayectorias:

### Traccar

Repository: https://github.com/traccar/traccar

Responsabilidades:

- Recepción de datos de dispositivos GPS.
- Interpretación de protocolos de comunicación.
- Identificación de dispositivos.
- Gestión de posiciones GPS.
- Integración con dispositivos físicos.
- Comunicación mediante REST API y WebSockets.
- Recepción de posiciones generadas por el simulador.

Utilizar Traccar como servicio independiente mediante Docker. Evitar modificar su código fuente salvo que sea estrictamente necesario.

### LeuvenMapMatching

Repository: https://github.com/wannesm/LeuvenMapMatching

Responsabilidades:

- Map Matching.
- Reconstrucción probabilística de trayectorias.
- Procesamiento de mediciones GPS faltantes.
- Identificación de recorridos sobre redes viales.
- Implementación de Hidden Markov Models (HMM).

Integrar esta biblioteca dentro de un servicio Python con FastAPI.

No utilizar Valhalla, GraphHopper, OSRM ni otros motores especializados de routing o map matching.

Se permite utilizar OpenStreetMap como fuente de datos geográficos y bibliotecas auxiliares para importar, procesar y visualizar su red vial.

## 3. Technology Stack

### Frontend

- React.
- TypeScript.
- Vite.
- Tailwind CSS.
- React Query.
- React Leaflet.
- OpenStreetMap.
- WebSockets.
- Recharts.

### Main Backend

- Java 21.
- Spring Boot.
- Spring Security.
- Spring Data JPA.
- Hibernate.
- Maven.
- JWT Authentication.
- REST API.
- WebSockets.
- Swagger / OpenAPI.
- Flyway.
- JUnit.

### Reconstruction Service

- Python.
- FastAPI.
- LeuvenMapMatching.
- NumPy.
- Pydantic.
- Pytest.

### Database and Messaging

- PostgreSQL.
- PostGIS.
- Redis.
- Redis Streams.
- SQLite para almacenamiento offline del simulador.

### Infrastructure

- Docker.
- Docker Compose.
- GitHub Actions.
- Environment variables.
- Health checks.
- Structured logging.

## 4. System Architecture

```text
GPS Devices / Python Simulator
              |
              v
        Traccar Server
              |
              v
     Spring Boot Backend
              |
              v
        Redis Streams
              |
       Telemetry Processor
              |
         Gap Detector
              |
       +------+------+
       |             |
       v             v
 Valid Position   Missing Segment
       |             |
       |             v
       |       Python FastAPI
       |             |
       |     LeuvenMapMatching
       |             |
       +------+------+
              |
              v
     PostgreSQL + PostGIS
              |
         Redis Cache
              |
          WebSockets
              |
       React Dashboard
```

Spring Boot será responsable de la lógica empresarial y de la coordinación de los servicios.

Python será responsable exclusivamente de los algoritmos geoespaciales y la reconstrucción de trayectorias.

Traccar será responsable de la comunicación con los dispositivos GPS.

## 5. Core Modules

Implementar los siguientes módulos:

- Authentication and Authorization.
- Fleet Management.
- Vehicle Management.
- Device Management.
- Driver Management.
- Telemetry Ingestion.
- Connection Monitoring.
- GPS Signal Monitoring.
- Offline Synchronization.
- Gap Detection.
- Route Reconstruction.
- Tracking History.
- Simulation Engine.
- Accuracy Analytics.
- Notifications and Alerts.

## 6. Vehicle Tracking

Cada vehículo debe estar asociado a un dispositivo GPS registrado en Traccar.

El sistema debe recibir y procesar:

- Latitude.
- Longitude.
- Altitude.
- Speed.
- Heading.
- GPS accuracy.
- GPS validity.
- Device identifier.
- Sequence number.
- Event identifier.
- Recorded timestamp.
- Received timestamp.

Utilizar UTC para todos los timestamps y unidades de medida consistentes.

Ejemplo de evento normalizado:

```json
{
  "eventId": "vehicle-001-10582",
  "vehicleId": "001",
  "deviceId": "GPS-001",
  "sequence": 10582,
  "latitude": 53.3498,
  "longitude": -6.2603,
  "speedKmh": 65,
  "heading": 125,
  "accuracyMeters": 4.5,
  "gpsValid": true,
  "recordedAt": "2026-12-14T14:00:00Z",
  "receivedAt": "2026-12-14T14:00:01Z"
}
```

## 7. Connectivity Failure Management

Diferenciar explícitamente dos problemas independientes:

### Internet Connection Loss

El dispositivo conserva la señal GPS, pero no puede transmitir información al servidor.

Implementar una arquitectura Store and Forward:

1. Obtener coordenadas GPS.
2. Almacenar el evento localmente en SQLite.
3. Intentar transmitir el evento.
4. Si no existe conexión, conservarlo.
5. Reintentar mediante exponential backoff con jitter.
6. Recuperar la conexión automáticamente.
7. Sincronizar los registros pendientes.
8. Eliminar registros locales únicamente después de confirmar su almacenamiento persistente.

Implementar:

- Persistent offline queue.
- Automatic reconnection.
- Batch synchronization.
- Acknowledgments.
- Event deduplication.
- Idempotency.
- Out-of-order event handling.

No asumir que una confirmación de transporte de Traccar equivale automáticamente a una confirmación de persistencia en nuestra aplicación. Definir y documentar el mecanismo de confirmación end-to-end.

### GPS Signal Loss

El dispositivo no puede obtener coordenadas GPS válidas.

El sistema debe:

- Detectar la ausencia de posiciones válidas.
- Registrar el inicio y final del tramo perdido.
- Conservar la última posición confirmada.
- Esperar la recuperación de la señal.
- Buscar registros offline pendientes.
- Reconstruir únicamente los tramos realmente faltantes.

Nunca generar coordenadas ficticias y almacenarlas como posiciones GPS reales.

## 8. Route Reconstruction Engine

Implementar un microservicio Python utilizando FastAPI y LeuvenMapMatching.

El motor debe utilizar:

- Hidden Markov Models.
- Map Matching.
- OpenStreetMap road networks.
- Distancia entre posiciones.
- Tiempo transcurrido.
- Velocidad anterior y posterior.
- Dirección anterior y posterior.
- Restricciones de circulación disponibles.
- Odómetro, cuando esté disponible.
- Contexto de posiciones anteriores y posteriores.

Importar la red vial de OpenStreetMap y convertirla en un grafo compatible con LeuvenMapMatching.

Comenzar con una región geográfica limitada a Dublín, Irlanda.

### Reconstruction Pipeline

```text
Detect missing GPS segment
           |
           v
Check pending offline records
           |
     +-----+-----+
     |           |
     v           v
 Records       Missing
 available     coordinates
     |           |
     v           v
 Recover       Load road graph
 real data          |
                    v
              Map Matching
                    |
                    v
             Evaluate routes
                    |
                    v
            Calculate quality
                    |
              +-----+-----+
              |           |
              v           v
          Estimated     Unknown
            route        route
```

Si LeuvenMapMatching no proporciona directamente alguna funcionalidad requerida, implementar la lógica auxiliar necesaria utilizando el grafo vial y algoritmos propios.

No introducir otro motor de routing.

### Reconstruction API

```http
POST /api/v1/reconstruct
```

Request example:

```json
{
  "vehicleId": "001",
  "gapId": "gap-123",
  "durationSeconds": 120,
  "startPosition": {
    "latitude": 53.3498,
    "longitude": -6.2603,
    "speedKmh": 65,
    "heading": 90
  },
  "endPosition": {
    "latitude": 53.3552,
    "longitude": -6.2315,
    "speedKmh": 58,
    "heading": 85
  }
}
```

Response example:

```json
{
  "gapId": "gap-123",
  "status": "RECONSTRUCTED",
  "algorithm": "HMM",
  "qualityScore": 0.87,
  "estimatedDistanceMeters": 2150,
  "processingTimeMs": 150,
  "positions": [],
  "alternativeRoutes": [],
  "warnings": []
}
```

Los valores del ejemplo son ilustrativos.

El qualityScore debe ser una métrica heurística propia, documentada y validada mediante pruebas. No presentarla como una probabilidad estadística calibrada.

Cuando no exista suficiente información para reconstruir una trayectoria fiable, devolver UNKNOWN.

## 9. Position Classification

Clasificar todas las posiciones según su procedencia:

| Type | Description | Map color |
|---|---|---|
| CONFIRMED | Real GPS position | Green |
| RECOVERED | Real GPS position recovered after reconnection | Blue |
| ESTIMATED | Algorithmically reconstructed position | Orange |
| UNKNOWN | Position cannot be determined | Red |

Mantener los datos GPS originales separados de las estimaciones.

Las posiciones estimadas deben poder ser reemplazadas o invalidadas cuando posteriormente lleguen registros GPS reales.

Conservar un historial de las reconstrucciones realizadas.

## 10. Vehicle Status

Administrar estados de conectividad y calidad de posicionamiento de manera independiente.

Connectivity status:

- ONLINE.
- DELAYED.
- OFFLINE.
- SYNCING.

GPS status:

- VALID.
- DEGRADED.
- LOST.
- UNKNOWN.

Reconstruction status:

- PENDING.
- PROCESSING.
- RECONSTRUCTED.
- FAILED.
- UNKNOWN.
- SUPERSEDED.

No confundir la última posición conocida con la posición actual del vehículo.

## 11. Vehicle Simulator

Desarrollar un simulador independiente en Python.

Debe permitir ejecutar el sistema completo sin hardware físico.

Características:

- Simular entre 1 y 100 vehículos.
- Utilizar rutas reales de la red vial de Dublín.
- Generar posiciones periódicas.
- Simular velocidades variables.
- Simular detenciones.
- Simular pérdida de Internet.
- Simular pérdida de señal GPS.
- Simular pérdida simultánea de ambas señales.
- Introducir ruido GPS.
- Simular latencia.
- Simular eventos duplicados.
- Simular eventos fuera de orden.
- Almacenar eventos pendientes en SQLite.
- Sincronizar automáticamente al recuperar conexión.

Transmitir posiciones a Traccar mediante un protocolo compatible, preferentemente OsmAnd para la primera implementación.

El simulador debe conservar un ground truth independiente con el recorrido real completo, incluso durante los fallos simulados.

El motor de reconstrucción no debe tener acceso al ground truth durante la reconstrucción.

Utilizarlo exclusivamente para evaluar la precisión del algoritmo.

## 12. Database Design

Diseñar una base de datos relacional normalizada utilizando PostgreSQL y PostGIS.

Entidades principales:

- organizations
- users
- roles
- user_roles
- fleets
- vehicles
- drivers
- devices
- trips
- gps_positions
- vehicle_last_positions
- connection_events
- gps_signal_events
- tracking_gaps
- reconstructed_routes
- reconstructed_positions
- reconstruction_attempts
- simulation_runs
- simulation_ground_truth
- reconstruction_metrics
- alerts
- audit_logs

Requisitos:

- Primary keys.
- Foreign keys.
- Unique constraints.
- Spatial indexes.
- Timestamp indexes.
- Event deduplication.
- Database migrations.
- Transaction management.
- Organization-level data isolation.

Utilizar geometrías PostGIS con SRID 4326 y conversiones geográficas apropiadas para calcular distancias en metros.

## 13. Frontend Requirements

Desarrollar una interfaz moderna de nivel profesional, responsive y en inglés.

### Dashboard

- Total vehicles.
- Online vehicles.
- Offline vehicles.
- Active trips.
- GPS signal losses.
- Pending reconstructions.
- Reconstruction success rate.
- Recent alerts.

### Live Tracking

- Interactive map.
- Real-time vehicle markers.
- Vehicle direction.
- Vehicle speed.
- Last known position.
- Last update timestamp.
- Connectivity status.
- GPS signal status.
- Fleet filters.
- Vehicle search.

### Trip History

- Historical routes.
- Timeline.
- Date filters.
- Trip duration.
- Total distance.
- Confirmed route segments.
- Recovered route segments.
- Estimated route segments.
- Unknown segments.

Utilizar líneas discontinuas para los tramos estimados.

No conectar automáticamente mediante líneas rectas los tramos desconocidos.

### Reconstruction Analytics

- Reconstruction attempts.
- Processing time.
- Quality score.
- Original versus reconstructed routes.
- Position error.
- Distance error.
- Reconstruction failures.

### Simulation Control Panel

- Number of vehicles.
- GPS update interval.
- Simulation speed.
- GPS failure duration.
- Internet failure duration.
- Failure probability.
- GPS noise.
- Start simulation.
- Pause simulation.
- Stop simulation.
- Reset simulation.

### Administration

- Vehicles CRUD.
- Drivers CRUD.
- Fleets CRUD.
- GPS devices CRUD.
- User management.
- Roles and permissions.

## 14. Repository Structure

```text
fleet-track/
├── frontend/
├── backend/
├── reconstruction-service/
│   ├── app/
│   ├── algorithms/
│   ├── map_matching/
│   ├── road_network/
│   ├── quality/
│   └── tests/
├── simulator/
│   ├── vehicles/
│   ├── routes/
│   ├── gps/
│   ├── connectivity/
│   ├── offline_storage/
│   └── tests/
├── infrastructure/
│   ├── traccar/
│   ├── postgres/
│   └── redis/
├── database/
├── maps/
├── tests/
│   ├── integration/
│   ├── performance/
│   └── e2e/
├── docs/
├── scripts/
├── .github/workflows/
├── docker-compose.yml
├── .env.example
├── AGENTS.md
└── README.md
```

## 15. Testing Requirements

Implementar unit tests, integration tests y end-to-end tests.

Escenarios obligatorios:

1. Normal vehicle tracking.
2. Internet loss with valid GPS signal.
3. GPS loss with active Internet connection.
4. Simultaneous GPS and Internet loss.
5. Automatic offline synchronization.
6. Duplicate events.
7. Out-of-order events.
8. Backend restart.
9. Simulator restart.
10. Reconstruction service unavailable.
11. Multiple possible routes.
12. Insufficient reconstruction data.
13. Late arrival of real GPS positions.
14. Unauthorized device.
15. Cross-organization access prevention.

Para evaluar las reconstrucciones, eliminar artificialmente segmentos de recorridos completos:

- 10 seconds.
- 30 seconds.
- 60 seconds.
- 5 minutes.
- 15 minutes.

Comparar los resultados con el ground truth.

Medir:

- Mean position error.
- Root mean square error.
- Maximum position error.
- Distance error.
- Road segment matching accuracy.
- Reconstruction success rate.
- Processing time.
- Unknown segment rate.

No establecer objetivos de precisión arbitrarios antes de obtener resultados experimentales.

## 16. Security Requirements

- JWT authentication.
- Role-based access control.
- Organization-level isolation.
- Device authentication.
- TLS-ready infrastructure.
- Input validation.
- Rate limiting.
- Secure environment variables.
- No hardcoded production credentials.
- Audit logging.
- Configurable data retention.
- GDPR-aware location tracking.

## 17. Deployment Requirements

El proyecto completo debe poder ejecutarse localmente mediante:

```bash
docker compose up --build -d
```

Docker Compose debe incluir:

- Frontend.
- Spring Boot backend.
- Python reconstruction service.
- Traccar.
- PostgreSQL with PostGIS.
- Redis.
- Vehicle simulator.

Implementar:

- Persistent volumes.
- Internal Docker networking.
- Health checks.
- Service restart policies.
- Database migrations.
- Initial seed data.
- Demo credentials.
- Automated Traccar device registration.
- Road network initialization.
- Environment configuration.

Evitar pasos manuales innecesarios.

## 18. Development Roadmap

### Phase 1 — Foundation

- Initialize repository.
- Configure Docker Compose.
- Initialize databases.
- Configure Traccar.
- Create backend and frontend skeletons.
- Establish communication between services.

### Phase 2 — Basic Tracking

- Implement vehicle and device management.
- Implement simulator.
- Integrate simulator with Traccar.
- Process telemetry.
- Display live vehicle positions.

### Phase 3 — Connectivity Resilience

- Implement SQLite offline storage.
- Implement automatic reconnection.
- Implement batch synchronization.
- Implement deduplication.
- Implement connectivity monitoring.
- Implement gap detection.

### Phase 4 — Route Reconstruction

- Import OpenStreetMap road network.
- Integrate LeuvenMapMatching.
- Implement reconstruction API.
- Implement route evaluation.
- Implement quality scoring.
- Persist estimated routes.

### Phase 5 — Visualization

- Implement historical routes.
- Display confirmed, recovered and estimated segments.
- Implement simulation control panel.
- Implement reconstruction analytics.

### Phase 6 — Quality Assurance

- Execute integration tests.
- Execute failure simulations.
- Validate reconstruction accuracy.
- Execute performance tests.
- Improve security.
- Complete documentation.

## 19. Acceptance Criteria

El MVP se considerará funcional cuando:

- Todos los servicios puedan iniciarse mediante Docker Compose.
- El simulador pueda generar múltiples vehículos.
- Traccar reciba posiciones correctamente.
- Los vehículos se visualicen en tiempo real.
- Las pérdidas de conexión sean detectadas.
- Las posiciones offline puedan recuperarse sin duplicados.
- Las pérdidas de GPS generen tracking gaps.
- LeuvenMapMatching sea utilizado realmente para reconstruir trayectorias.
- Los segmentos estimados se distingan visualmente de los reales.
- Las posiciones reales tardías puedan invalidar estimaciones anteriores.
- El sistema pueda devolver UNKNOWN cuando no exista suficiente información.
- Las reconstrucciones puedan compararse con el ground truth.
- Los principales escenarios de integración estén cubiertos por pruebas automatizadas.
- El README permita reproducir el entorno completo.

## 20. Instructions for Codex

Act as a senior full-stack software engineer and software architect.

Before implementing:

1. Inspect the official Traccar and LeuvenMapMatching repositories.
2. Verify their current APIs, licenses, dependencies and integration requirements.
3. Identify technical limitations.
4. Validate the proposed architecture.
5. Create an implementation plan.
6. Create AGENTS.md with persistent project instructions.
7. Document architectural decisions using ADRs.

During implementation:

- Follow SOLID principles.
- Apply Clean Architecture where appropriate.
- Prefer maintainable solutions over unnecessary complexity.
- Use explicit types and DTOs.
- Implement real functionality instead of placeholders.
- Avoid mocked integrations in production code.
- Pin compatible dependency versions.
- Document API contracts.
- Handle errors explicitly.
- Run tests after completing each development phase.
- Verify communication between all services.
- Commit changes incrementally.
- Maintain a PROJECT_STATUS.md file with completed tasks, pending tasks, blockers and technical decisions.

Do not claim that a functionality is implemented unless it has been implemented and verified.

If a proposed feature is not supported directly by Traccar or LeuvenMapMatching, investigate the limitation and implement an appropriate auxiliary solution without introducing another specialized tracking or routing engine.

Prioritize a fully functional end-to-end MVP before adding advanced features.

Begin development with Phase 1 and continue incrementally through the remaining phases.