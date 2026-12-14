# ADR 0003 · Reconstrucción versionada de tramos faltantes

**Estado** · Propuesto

## Contexto

Una pérdida de GPS reduce las observaciones disponibles. Varias rutas pueden ser compatibles y la llegada de datos reales puede cambiar la interpretación del tramo.

## Decisión

Reconstruir solo intervalos que sigan faltando tras revisar la sincronización y la cobertura real. Usar LeuvenMapMatching con una red dirigida de OpenStreetMap para Dublín y una evaluación heurística con límites documentados. Registrar `UNKNOWN` si la evidencia no permite publicar una estimación. Mantener las reconstrucciones, métricas e intentos versionados y marcar como `SUPERSEDED` las estimaciones afectadas por datos tardíos.

## Consecuencias y validación

El mapa y las API deben mostrar procedencia y distinguir la geometría estimada de la observada. Verificar que la finalización de un trabajo antiguo no restaure una ruta invalidada. Evaluar el algoritmo con rutas reproducibles y casos ambiguos, manteniendo la verdad de referencia fuera del servicio de reconstrucción.
