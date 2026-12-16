# ADR 0007 · Eficiencia del viaje y costes en EUR

## Contexto

El mapa puede mostrar posiciones recibidas, rutas reconstruidas y huecos desconocidos. Una reconstrucción no es una medición. La jornada de un conductor tampoco coincide necesariamente con la duración de un viaje.

## Decisión

- El plan usa la distancia introducida por el administrador o, en su defecto, la longitud geodésica de la línea planificada. Compara los horarios y el número de paradas planificadas con la duración transcurrida y las paradas observadas. Las paradas detectadas por GPS no confirman visitas a los lugares planificados.
- La distancia medida suma segmentos GPS contiguos, sin cruzar un intervalo de más de 30 segundos ni una pérdida GPS. Se descartan los pares a velocidad de parada (ambos extremos a 3 km/h o menos). La distancia de una reconstrucción se presenta por separado y nunca completa la distancia medida. Si la cobertura es parcial, no se publica el coste registrado por kilómetro.
- El avance del conductor es temporal: usa el tiempo desde la salida frente a la duración planificada, con un máximo de 99% hasta registrar la llegada. El horario estimado sigue siendo el del plan ajustado por el retraso de salida, no una predicción de tráfico.
- El administrador registra los importes de combustible, peajes y tarifa horaria en EUR, en columnas separadas para estimaciones y registros. Los valores ausentes no son cero. El coste estimado de mano de obra usa la duración planificada; el registrado usa las jornadas cerradas que coinciden con el viaje. Los solapamientos se unen, las interrupciones GPS no se descuentan y una jornada abierta que podría coincidir impide calcular un total registrado definitivo. No se reparten costes contables entre monedas ni se procesan nóminas.
- El coste total solo se calcula con los tres componentes, y el coste por kilómetro requiere una distancia positiva. El conductor recibe el avance y las comparaciones de ruta, no los datos de costes. La base guarda la configuración por organización y viaje, y la edición queda registrada en la auditoría.

## Evidencia

La prueba de integración usa viajes, rutas y jornadas sintéticos para verificar precisión monetaria, solapamientos, kilómetros estimados y medidos, huecos, avance y límites de acceso.
