# Plan de desarrollo de FleetTrack

FleetTrack permitirá a operadores y administradores de flota seguir vehículos en tiempo real, recuperar posiciones registradas sin conexión y revisar qué partes de un trayecto se midieron, se estimaron o son desconocidas. La primera entrega es una demo local en Dublín con vehículos simulados. La interfaz será responsive y en inglés.

La [especificación completa](PROJECT_CONTEXT.md) define el alcance. La [arquitectura](ARCHITECTURE.md) describe los contratos propuestos. El [estado del proyecto](PROJECT_STATUS.md) registra el progreso real.

## Alcance y supuestos

- El objetivo inicial es una demostración reproducible mediante Docker Compose, con una organización de demo y una segunda organización en datos de prueba para comprobar el aislamiento.
- La primera demostración de extremo a extremo usa un vehículo y una ruta de Dublín. El MVP completo incluye entre 1 y 100 vehículos, histórico, administración, alertas, panel del simulador y analítica.
- Traccar y LeuvenMapMatching serán los únicos motores especializados. El hardware físico, la expansión geográfica y el despliegue público quedan para fases posteriores al MVP.
- Los hitos se ejecutan según dependencias. Se estimarán fechas después de cerrar las pruebas de integración iniciales y conocer la capacidad del equipo.

## Fase 1 · Base y pruebas de integración

**Resultado.** Un entorno local reproducible con una prueba de integración por cada dependencia crítica.

1. Inicializar Git y el monorepo. Crear los esqueletos de frontend, backend, reconstrucción y simulador, junto con Compose, configuración de ejemplo, CI y un primer chequeo de arranque.
2. Levantar Traccar, PostgreSQL/PostGIS y Redis con volúmenes, health checks y redes internas. Preparar migraciones Flyway, datos de demo y registro idempotente de un dispositivo en Traccar.
3. Enviar una observación histórica y una reciente por OsmAnd. Comprobar `eventId`, secuencia, validez, conversión de unidades y consulta histórica. Cortar el WebSocket y comprobar que la consulta REST permite recuperar lo perdido. Probar también el tratamiento de una observación inválida sin coordenadas.
4. Probar LeuvenMapMatching con un grafo de una zona reducida de Dublín. Confirmar que conecta observaciones separadas en una ruta conocida y que el adaptador puede descartar resultados incompletos o ambiguos. Fijar versiones de las imágenes, Python y dependencias tras comprobar su compatibilidad.

**Cierre.** Los siete servicios arrancan localmente y pasan sus verificaciones de salud. Quedan registrados los comandos y resultados de ambas pruebas, los límites observados y los ADR revisados. La prueba de Traccar debe demostrar una identidad estable del evento antes de implementar el borrado de la cola offline.

## Fase 2 · Seguimiento en vivo

**Depende de** la integración de Traccar y del arranque local de la fase 1.

1. Implementar organizaciones, usuarios, roles, flotas, vehículos y asignación a dispositivos. Añadir autenticación JWT y controles de acceso en REST y WebSocket desde el primer flujo usable.
2. Crear una ruta reproducible y un vehículo simulado. Recibir telemetría por Traccar, normalizarla en Spring Boot, procesarla a través de Redis Streams y persistirla en PostgreSQL/PostGIS. Mantener el último punto GPS válido por vehículo.
3. Mostrar un mapa en inglés con posición, rumbo, velocidad, hora y antigüedad de la última observación. Añadir filtros por flota y búsqueda por vehículo. Tras una reconexión del navegador, recuperar el estado mediante REST.

**Cierre.** Un operador autenticado ve moverse un vehículo generado por el simulador. La misma observación queda verificable en Traccar y FleetTrack. La posición reciente se recupera al recargar la página y una segunda organización carece de acceso al vehículo.

## Fase 3 · Resiliencia y detección de huecos

**Depende de** la ingesta y la identidad de eventos resueltas en las fases 1 y 2.

1. Implementar escritura previa en SQLite, reintentos con backoff exponencial y jitter, sincronización por lotes y consulta de confirmaciones autenticada. Borrar cada evento local tras la confirmación de persistencia en FleetTrack. Conservar la cola tras reiniciar.
2. Deduplicar por dispositivo y evento, procesar mensajes fuera de orden y recuperar interrupciones del consumidor y del WebSocket de Traccar. Documentar la política de reconciliación y validar llegadas tardías más allá de la ventana normal.
3. Calcular conectividad y estado GPS por separado. Detectar huecos con marcas de tiempo de captura y evidencia de señal. Esperar a que concluya la sincronización o venza el plazo configurado antes de clasificar el tramo. Cerrar huecos cubiertos por datos reales y conservar los tramos parciales pendientes.
4. Ampliar el simulador con fallos independientes y simultáneos, latencia, ruido, duplicados, desorden y detenciones. Guardar la verdad de referencia por ejecución con una semilla reproducible.

**Cierre.** Una interrupción de Internet con GPS válido termina en posiciones `RECOVERED` sin duplicados. Una pérdida de GPS deja un hueco. Un fallo simultáneo recupera los puntos válidos y mantiene los intervalos sin observaciones. Reiniciar el simulador o el backend conserva los eventos pendientes y el estado confirmado.

## Fase 4 · Reconstrucción de rutas

**Depende de** los huecos de la fase 3 y de la prueba de compatibilidad geoespacial de la fase 1.

1. Automatizar la importación versionada de OSM para Dublín. Construir un grafo dirigido con geometrías, sentidos y restricciones disponibles. Probar la conectividad del grafo y documentar las restricciones soportadas.
2. Implementar `POST /api/v1/reconstruct` en FastAPI. Usar LeuvenMapMatching con muestras anteriores y posteriores al hueco. Evaluar los candidatos con duración, distancia, rumbo, velocidad y odómetro cuando exista. Limitar tiempo de proceso y devolver `UNKNOWN` ante evidencia insuficiente, búsqueda agotada sin resultado defendible o ambigüedad.
3. Integrar trabajos recuperables y versionados con Spring Boot. Persistir intentos, puntuación heurística, geometría estimada y motivos de abstención. Recalcular la cobertura con datos tardíos y marcar la versión anterior como `SUPERSEDED`.
4. Evaluar intervalos cortados de **10 s, 30 s, 60 s, 5 min y 15 min** en rutas reproducibles. Medir error medio, RMSE y máximo de posición, error de distancia, coincidencia de aristas viales, tasa de reconstrucción, tasa de `UNKNOWN` y tiempo de proceso. Definir la alineación temporal y los denominadores. Ajustar la heurística con rutas distintas de las reservadas para evaluación.

**Cierre.** Existe al menos un tramo estimado por el HMM real y ejemplos reproducibles de rutas ambiguas, fuera del mapa o insuficientes. Un fallo temporal de FastAPI se recupera mediante reintentos acotados. Una posición real tardía invalida la estimación anterior y conserva su historial. Queda publicado un informe base sin objetivos de precisión prefijados.

## Fase 5 · Producto operable

**Depende de** los contratos de seguimiento, recuperación y reconstrucción de las fases anteriores.

1. Completar dashboard, histórico de viajes con filtros y línea de tiempo, y detalle de intentos y errores de reconstrucción. Mostrar confirmados en verde, recuperados en azul y estimados en naranja con línea discontinua. Mostrar huecos desconocidos en rojo en la línea de tiempo, sin unir sus extremos en el mapa.
2. Completar los CRUD de flotas, vehículos, conductores, dispositivos, usuarios y permisos. Añadir alertas recientes por pérdida de conectividad, pérdida de GPS y fallos de reconstrucción, con auditoría y alcance por organización.
3. Añadir controles para iniciar, pausar, detener y reiniciar la simulación. Exponer cantidad de vehículos, frecuencia, velocidad de simulación, duración y probabilidad de fallos y ruido. Restringir los controles a usuarios autorizados.

**Cierre.** Un operador completa desde el navegador la demo de seguimiento, desconexión, recuperación, revisión del histórico y análisis. Un administrador puede configurar la flota de demo. Los estados y procedencias se entienden por etiquetas y estilos además del color.

## Fase 6 · Validación y entrega

**Depende de** una demo completa de la fase 5.

1. Automatizar la matriz E2E especificada. Cubrir seguimiento normal, pérdida de Internet, pérdida de GPS, fallo simultáneo, sincronización automática, duplicados, desorden, reinicio de backend, reinicio del simulador, caída de reconstrucción, rutas ambiguas, datos insuficientes, datos reales tardíos, dispositivo no autorizado y acceso cruzado entre organizaciones.
2. Probar **1, 10 y 100 vehículos**, con frecuencia de emisión documentada y una reconexión simultánea que genere ráfagas. Registrar latencia de ingesta y de visualización, retraso de sincronización, tiempos de reconstrucción y pérdida o duplicación de eventos.
3. Verificar autenticación de dispositivos, permisos por recurso, auditoría, validación, límites de tasa, secretos de demo, preparación para TLS y retención configurable. Probar aislamiento en consultas, suscripciones, trabajos y exportaciones disponibles.
4. Ejecutar una instalación limpia con `docker compose up --build -d`. Verificar volúmenes, inicialización de la red vial, datos de demo, health checks y recuperación tras reiniciar. Completar el README con la secuencia de demo y los resultados de validación.

**Cierre del MVP.** Una persona puede reproducir la demo sin hardware, observar la recuperación offline y una reconstrucción real en el mapa, comprobar un resultado `UNKNOWN` y ver una estimación invalidada por datos tardíos. CI ejecuta las pruebas definidas y el informe de precisión y carga queda disponible.
