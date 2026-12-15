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
