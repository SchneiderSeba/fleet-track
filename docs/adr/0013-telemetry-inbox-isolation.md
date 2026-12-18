# ADR 0013: Aislar el procesamiento de cada posición GPS

**Estado:** implementado, pendiente de despliegue.

PostgreSQL es la autoridad para las posiciones pendientes, confirmadas y en
cuarentena. La entrada normaliza los valores de Traccar y conserva el original
para el historial y el diagnóstico. Los eventos antiguos se normalizan al salir
del inbox. Redis avisa después del commit y puede perder avisos sin perder
posiciones. Un fallo de base revierte solo ese evento y persiste un reintento
con espera creciente. Los valores inválidos no reingresan automáticamente.

La transacción bloquea primero la ranura del simulador y luego el evento,
manteniendo el orden de limpieza. La inserción de posición y la confirmación
son atómicas. El HTTP de recepción de Traccar no equivale a confirmación:
la retirada de una lectura rechazada de la cola del simulador usa un resultado
terminal separado. El diagnóstico administrativo comparte solo metadatos de
la organización actual; los payloads con ubicación no se exponen.
