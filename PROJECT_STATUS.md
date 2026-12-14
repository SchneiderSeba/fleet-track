# Estado de FleetTrack

Última actualización · 14 de diciembre de 2026

Estado · Implementación inicial y pruebas de integración

## Completado

- Se preservó la especificación original en [PROJECT_CONTEXT.md](PROJECT_CONTEXT.md).
- Se prepararon el [plan por fases](ROADMAP.md), la [arquitectura propuesta](ARCHITECTURE.md) y los [ADR iniciales](docs/adr/README.md).
- Se revisaron las API, licencias y documentación de Traccar y LeuvenMapMatching.
- Se creó el repositorio privado `SchneiderSeba/fleet-track` y se separaron los siete servicios.
- Se añadió `/driver` para capturar ubicación, registrar el teléfono en Traccar y confirmar cada posición guardada. La prueba de integración verifica el recorrido con una posición de ejemplo.

## Pendiente

| Fase | Estado |
| --- | --- |
| 1. Base y pruebas de integración | Contenedores y migración inicial. Validación en curso |
| 2. Seguimiento en vivo | Ingesta, geolocalización móvil y mapa inicial. Validación en curso |
| 3. Resiliencia y detección de huecos | Cola persistente, confirmaciones, estados y detector inicial. Pendiente completar reconciliación histórica |
| 4. Reconstrucción de rutas | Grafo de Dublín y HMM inicial. Pendientes evaluación comparativa, restricciones de giro y alternativas |
| 5. Producto operable | Histórico, analítica básica y controles. Pendientes administración completa, viajes y alertas |
| 6. Validación y entrega | Pendientes matriz completa, rendimiento y prueba con un móvil físico |

## Validaciones y decisiones abiertas

| Validación o decisión | Resolver en |
| --- | --- |
| Versión de Traccar, formato OsmAnd, identidad estable, observaciones inválidas y recuperación por REST | Fase 1 |
| Compatibilidad de Python y dependencias, límites del grafo y artefacto OSM reproducible | Fase 1 |
| Plazos de conectividad, cierre de sincronización y política de reconciliación histórica | Fase 3 |
| Ponderaciones de la heurística y condiciones para devolver `UNKNOWN` | Fase 4 |
| Retención de datos y parámetros de operación fuera de la demo | Antes de usar datos reales |

La implementación usa el reenvío JSON de Traccar para la ingesta en vivo. PostgreSQL conserva la bandeja de entrada antes de notificar por Redis Streams. Los simuladores y los teléfonos reintentan hasta recibir confirmación de persistencia.

## Próximo hito

Verificar el flujo GPS de extremo a extremo desde el dominio HTTPS y registrar el resultado de la prueba con un navegador móvil físico.
