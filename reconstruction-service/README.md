# Servicio de reconstrucción

[app.py](app.py) expone una API interna de FastAPI. Recibe posiciones alrededor de un hueco y estima un recorrido sobre el grafo vial dirigido de Dublín mediante LeuvenMapMatching.

```mermaid
flowchart LR
    A["Hueco y posiciones de referencia"] --> B["Validación de tiempo y distancia"]
    C["Extracto vial de Dublín"] --> D["Grafo vial dirigido"]
    B --> E["LeuvenMapMatching"]
    D --> E
    E --> F{"Evaluación heurística"}
    F -->|"Ruta admisible"| G["RECONSTRUCTED"]
    F -->|"Evidencia insuficiente"| H["UNKNOWN"]
    G --> I["Backend guarda el intento"]
    H --> I
```

| Endpoint | Uso |
| --- | --- |
| `POST /api/v1/reconstruct` | Recibe duración, posiciones de inicio y fin y, opcionalmente, observaciones de contexto u odómetro. Devuelve estado, geometría estimada, puntuación, duración de procesamiento y advertencias |
| `GET /demo/route?seed=1` | Genera una ruta reproducible para un vehículo simulado a partir del grafo |
| `GET /health` | Comprueba que responde el proceso HTTP |

El servicio recorta el área de búsqueda y aplica umbrales de distancia, tiempo y ajuste a los extremos. La puntuación es heurística. La cobertura se limita al extracto incluido y la respuesta actual entrega una ruta candidata. El backend guarda el resultado separado de las lecturas GPS reales. Consulta [MAP_DATA.md](MAP_DATA.md) para la cobertura y actualización del extracto.

La solicitud puede indicar `vehicleProfile` como `CAR`, `VAN` (furgoneta ligera) o `TRUCK`. El grafo filtra vías peatonales, accesos restringidos y sentidos de circulación. Las vías con límites físicos o restricciones condicionales se omiten cuando la implementación carece de datos para resolverlas. Para restricciones de giro aplicables, se descarta el acceso al giro como medida conservadora. La disponibilidad de resultados depende de las etiquetas y la cobertura del extracto.

## Abstención por ambigüedad

Después del ajuste HMM, el motor sondea alternativas en el grafo dirigido entre las mismas anclas ajustadas, excluyendo aristas distribuidas a lo largo de la ruta candidata. Si encuentra un camino de longitud comparable con suficiente recorrido por vías distintas, responde `UNKNOWN`, sin geometría, y explica por qué. La búsqueda es acotada: que no encuentre otra ruta no demuestra que la estimación sea la única posible. El cambio no reevalúa automáticamente resultados que ya estuvieran guardados.

## Evaluación reproducible

```bash
docker compose exec -T reconstruction python evaluate_replay.py
```

O ejecuta `python evaluate_replay.py` desde este módulo tras instalar `requirements.txt`. El informe JSON contiene 4 casos controlados y 12 recortes generados con semillas fijas sobre el extracto incluido de Dublín. Las rutas de referencia se guardan fuera de la solicitud al motor: este solo recibe las anclas y la duración.

| Muestra | Estimados / total | Error absoluto medio | Coincidencia vial media | Abstención |
| --- | ---: | ---: | ---: | ---: |
| Controlada | 1 / 4 | 0,00 m | 100,00% | 75,00% |
| Dublín sintético | 11 / 12 | 2,03 m | 98,16% | 8,33% |

El error es la diferencia absoluta de distancias. La coincidencia es la longitud compartida de aristas dirigidas dividida por la longitud de su unión. Ambas se calculan solo para los casos reconstruidos; la abstención usa todos los casos. Los valores describen únicamente este conjunto sintético con anclas exactas.

Para `/demo/route`, el grafo de simulación también omite vías de servicio y nodos con barreras de acceso; las superficies etiquetadas como áreas no se usan como calles. Cada paso corresponde a una arista dirigida del extracto. La simulación no depende de un servicio de ruteo externo ni garantiza la vigencia de los datos de OSM.
