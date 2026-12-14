# Arquitectura de FleetTrack

Diseño propuesto para el MVP. El [plan de desarrollo](ROADMAP.md) indica cuándo verificar cada contrato y los [ADR](docs/adr/README.md) registran sus decisiones.

La implementación inicial usa reenvío JSON de Traccar para el flujo en vivo y una bandeja de entrada en PostgreSQL para recuperar trabajos. El adaptador de reconciliación por REST descrito en este documento sigue pendiente.

## Servicios y propietarios de datos

| Componente | Responsabilidad |
| --- | --- |
| Simulador Python | Generar posiciones, fallos y eventos de estado. Mantener la cola SQLite y un registro separado de verdad de referencia por ejecución |
| Traccar en Docker | Recibir posiciones OsmAnd, identificar dispositivos y exponer telemetría mediante REST y WebSocket. Gestionar su propio almacenamiento y sus migraciones |
| Spring Boot, Java 21 | Autenticación, organizaciones, flotas, admisión de telemetría, sincronización, detección de huecos, coordinación de reconstrucciones, REST/OpenAPI y WebSockets del dashboard |
| Redis Streams y Redis | Distribución recuperable de trabajo y caché de lectura. PostgreSQL conserva los registros definitivos de FleetTrack |
| PostgreSQL/PostGIS | Telemetría original, proyecciones, estados, viajes, huecos, reconstrucciones, alertas, auditoría y métricas. Flyway gestiona el esquema de FleetTrack |
| FastAPI y LeuvenMapMatching | Cargar el grafo vial versionado, ejecutar el HMM y evaluar las trayectorias candidatas |
| React, TypeScript y Vite | Dashboard en inglés con TanStack Query, React Leaflet, Tailwind y Recharts |

```text
Simulador con SQLite → entrada autenticada → Traccar (OsmAnd)
                                          → estado / confirmaciones (Spring Boot)
Traccar → WebSocket y REST → Spring Boot → Redis Streams → procesador
                                                        → PostgreSQL/PostGIS
                                       huecos persistidos → FastAPI + grafo OSM
                                       resultados         → PostgreSQL/PostGIS
React ← REST y WebSocket ← Spring Boot ← PostgreSQL/PostGIS y caché Redis
```

La entrada autenticada representa el límite de confianza del simulador. Su implementación concreta se decide en la fase 1. La telemetría de posición pasa por Traccar y el canal de estado de FleetTrack transporta señales y metadatos de sincronización.

## Contrato de telemetría

- El simulador asigna un `eventId` estable y una secuencia por dispositivo que se preservan en SQLite y viajan como atributos OsmAnd. Los reintentos conservan ambos valores. El adaptador resuelve el vehículo y la organización a partir de la asignación del dispositivo conocida por el servidor.
- Spring Boot normaliza `eventId`, vehículo, dispositivo, secuencia, coordenadas, altitud, rumbo, velocidad, precisión, validez, `recordedAt` y `receivedAt`. Se usa UTC, km/h, grados y metros. El servicio asigna `receivedAt` al recibir cada evento por primera vez y usa `recordedAt` para ordenar el historial.
- Usar restricciones únicas por identidad de evento del dispositivo. Guardar recepciones y posiciones reales de forma transaccional junto con su efecto en el último estado conocido. Un evento tardío completa el historial y solo avanza el marcador si es el punto GPS válido más reciente. Un mismo ID con contenido incompatible produce un conflicto trazable.
- Consumir el stream con entrega al menos una vez y confirmar el mensaje de Redis tras el commit en PostgreSQL. Reintentar trabajo interrumpido y reconciliar la ingesta con Traccar por ventanas y deduplicación. Probar posiciones antiguas, páginas llenas, reinicios y reconexiones antes de fijar la estrategia operativa.
- Usar WebSocket de Traccar para baja latencia y REST para recuperar interrupciones. Traccar documenta autenticación del canal WebSocket mediante cookie de sesión y consulta histórica de posiciones. OsmAnd admite atributos personalizados y usa nudos por defecto, salvo configuración explícita. [API de Traccar](https://www.traccar.org/traccar-api/) · [Referencia REST](https://www.traccar.org/api-reference/#tag/Positions/paths/~1positions/get) · [OsmAnd](https://www.traccar.org/osmand/)

## Persistencia y sincronización

1. El simulador persiste antes de enviar y conserva la cola entre ejecuciones.
2. Al recuperar conexión, declara que está sincronizando y reenvía pendientes en lotes acotados. El envío de posiciones puede consistir en varias solicitudes OsmAnd. Una observación de pérdida GPS sin coordenadas se registra como evento de señal autenticado en FleetTrack. El comportamiento de Traccar con observaciones inválidas se valida en la primera fase.
3. Spring Boot proporciona un contrato de consulta por lote de eventos con confirmación individual, autenticado y acotado al dispositivo. La confirmación indica que FleetTrack ya comprometió su registro canónico en PostgreSQL. Si falta la confirmación, el simulador conserva el registro y reintenta. La respuesta HTTP de Traccar solo confirma el resultado del transporte a ese servicio.
4. El simulador anuncia cierre de sincronización cuando se han confirmado sus pendientes. El backend controla transiciones y plazos y conserva el historial de conexión y señal. Si falta evidencia, el estado GPS puede permanecer `UNKNOWN` aunque la conectividad esté `OFFLINE`.

## Huecos y reconstrucción

- La conectividad usa `ONLINE`, `DELAYED`, `OFFLINE` y `SYNCING`. El estado GPS usa `VALID`, `DEGRADED`, `LOST` y `UNKNOWN`. La interfaz muestra la última posición conocida con su hora.
- El detector trabaja con el tiempo de captura y revisa la cobertura con cada evento tardío. Tras la sincronización o el vencimiento de una ventana configurada, un hueco con anclas válidas puede generar un trabajo versionado. Un hueco abierto sin anclas suficientes permanece visible con geometría desconocida.
- Spring Boot envía a `POST /api/v1/reconstruct` el `gapId`, duración, anclas y observaciones de contexto. FastAPI devuelve estado, geometría estimada si existe, puntuación heurística, distancia, tiempo de proceso, alternativas viables y advertencias, según el contrato de la especificación. El trabajo registra la versión del grafo y de la heurística. Un fallo de servicio devuelve el trabajo a reintento acotado y puede terminar en `FAILED`. La falta de evidencia termina en `UNKNOWN`.
- Los datos reales (`CONFIRMED` o `RECOVERED`) y las estimaciones (`ESTIMATED`) tienen persistencia propia. Un tramo `UNKNOWN` se representa por sus límites temporales y causa, sin inventar geometría. Si llegan mediciones posteriores, el backend marca como `SUPERSEDED` el resultado afectado y reconstruye, cuando proceda, los subtramos restantes. Una respuesta solo puede publicarse si el hueco sigue en la revisión solicitada.
- La verdad de referencia se expone exclusivamente al flujo de evaluación. Los trabajos de reconstrucción reciben únicamente observaciones disponibles, datos derivados de ellas y el grafo vial.

## Captura con un teléfono

La ruta HTTPS `/driver` pide permiso de geolocalización y captura lecturas mientras la página está activa. Cada navegador conserva un identificador y una cola local acotada. Un usuario con sesión puede registrar su dispositivo y enviar las posiciones a Spring Boot. El backend resuelve la identidad del teléfono a partir de la organización, el usuario y el navegador, registra el dispositivo en Traccar y envía la lectura por OsmAnd. El navegador reintenta con el mismo identificador hasta que el endpoint confirma la posición comprometida en PostgreSQL.

## Datos y acceso

- Las migraciones agrupan identidad y permisos, inventario de flotas y asignaciones, telemetría y estados, viajes y reconstrucciones, simulación y evaluación, alertas y auditoría. Los datos espaciales se almacenan con SRID 4326, con índices GiST para consultas espaciales y operaciones geográficas o proyección local para distancias en metros. Se conservan índices temporales por vehículo y de acceso por organización.
- Los permisos se evalúan al acceder a cada recurso, admitir telemetría, consultar confirmaciones y abrir suscripciones. Usar cuentas de servicio de alcance mínimo, autenticación de los emisores y registro automatizado de dispositivos autorizados. Mantener privadas las interfaces internas de Traccar, Redis, PostGIS y FastAPI.
- El entorno local usa volúmenes, health checks, reinicios, logs estructurados, seed de demo y preparación para TLS. La política de retención será configurable antes de trabajar con datos reales. Las credenciales de despliegue se inyectan por entorno.

## Revisión documental de dependencias

- **Traccar.** Apache-2.0, imagen Docker oficial y API REST/WebSocket. El aislamiento de su almacenamiento permite actualizarlo independientemente. La fase 1 fijará un tag y verificará que el decodificador y los filtros preservan los atributos y los eventos históricos. [Repositorio](https://github.com/traccar/traccar) · [Docker](https://www.traccar.org/docker/) · [Protocolo OsmAnd](https://www.traccar.org/osmand/)
- **LeuvenMapMatching.** Apache-2.0. PyPI publica la versión 1.1.4 como candidata para la prueba. Su documentación describe los estados no emisores para inferir aristas entre observaciones. NumPy y SciPy forman parte de la instalación que se comprobará con la versión elegida de Python. El plan incorpora lógica de evaluación vial y abstención porque el resultado del HMM por sí solo no resuelve la ambigüedad de un hueco. [Repositorio](https://github.com/wannesm/LeuvenMapMatching) · [Paquete en PyPI](https://pypi.org/project/leuvenmapmatching/) · [Ejemplos del HMM](https://leuvenmapmatching.readthedocs.io/en/latest/usage/introduction.html)
- **OpenStreetMap.** El grafo vial tendrá un extracto versionado, procedencia y atribución. Documentar la licencia ODbL y revisar las condiciones del proveedor de teselas para cualquier despliegue público. [Licencia y atribución de OSM](https://www.openstreetmap.org/copyright)
