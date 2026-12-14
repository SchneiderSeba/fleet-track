# ADR 0001 · Traccar como frontera de telemetría

**Estado** · Propuesto

## Contexto

FleetTrack debe recibir posiciones de vehículos simulados y poder incorporar dispositivos físicos mediante protocolos compatibles.

## Decisión

Ejecutar Traccar como servicio independiente. Usar OsmAnd para las posiciones del simulador, WebSocket para observaciones en vivo y REST para recuperar posiciones que falten al reanudar la ingesta. Spring Boot gestiona las asignaciones de dispositivos y los permisos de negocio de FleetTrack. El almacenamiento de Traccar tiene credenciales y migraciones propias.

## Consecuencias y validación

La integración depende de que la versión elegida preserve los identificadores y las marcas de tiempo al aceptar, guardar y exponer posiciones. Probar un dispositivo registrado, uno desconocido, atributos personalizados, una posición tardía, señal GPS inválida y reconexión del consumidor. Documentar explícitamente el comportamiento de paginación, los filtros activados y los campos disponibles.
