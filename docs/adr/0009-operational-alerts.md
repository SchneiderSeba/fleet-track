# ADR 0009: reconciliar alertas operativas desde observaciones persistidas

**Estado:** aceptado.

La ausencia de un heartbeat no produce un evento en el flujo de telemetría.
Por eso el backend evalúa las condiciones cada cinco segundos y conserva el
ciclo del incidente en PostgreSQL, en lugar de inferirlo en cada navegador.
Un bloqueo transaccional y una restricción de unicidad para el incidente abierto
cubren reintentos, ejecuciones simultáneas y reinicios. No se agrega otro servicio.

Se usan tres condiciones separadas: contacto, pérdida explícita de GPS y desvío
medido respecto a la línea planificada. Una interrupción o una posición demasiado
antigua no prueba que una condición haya mejorado. Cerrar por fin de monitoreo
(por ejemplo, vehículo simulado detenido o viaje terminado) no se muestra como
recuperación. Reconocer un incidente registra al administrador y no cambia su estado.

El resultado es un panel interno, no una alarma de seguridad ni un sistema de
navegación. No hay envío de mensajes externos, inferencia con tramos reconstruidos
ni retroactividad a incidentes anteriores a la primera evaluación. Las pruebas
sintéticas reproducen inicio, reconocimiento y recuperación, además de pistas
equívocas y acceso entre organizaciones.
