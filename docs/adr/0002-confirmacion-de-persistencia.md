# ADR 0002 · Confirmación tras persistencia en FleetTrack

**Estado** · Propuesto

## Contexto

Entre la recepción de una solicitud de telemetría y el guardado en FleetTrack pueden interrumpirse Traccar, Redis, los consumidores, la red o el simulador.

## Decisión

El simulador escribe primero en SQLite. El backend confirma cada evento por identidad de dispositivo y evento cuando su registro canónico está comprometido en PostgreSQL. Los reintentos reutilizan el identificador original y el consumidor aplica una restricción de unicidad en la base de datos. El simulador elimina de la cola los eventos confirmados.

## Consecuencias y validación

La cola puede crecer durante una interrupción prolongada y debe poder medirse. Verificar pérdida de la respuesta, reinicios antes y después del commit, entregas duplicadas, posiciones históricas y sincronización parcial. Registrar la estrategia para recuperar eventos de Traccar por REST cuando se interrumpe la entrega al backend.
