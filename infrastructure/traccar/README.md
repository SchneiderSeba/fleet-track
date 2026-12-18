# Traccar

FleetTrack ejecuta la imagen de Traccar como un servicio independiente. Su [configuración](traccar.xml) habilita OsmAnd en el puerto interno `5055`, el reenvío HTTP en JSON y los reintentos de reenvío. El backend y el simulador usan la API interna en `8082` para el registro y la gestión de dispositivos.

```mermaid
flowchart LR
    A["Backend móvil o simulador"] -->|"OsmAnd 5055"| B["Traccar"]
    B --> C["H2 persistente"]
    B -->|"HTTP JSON autenticado"| D["Backend /internal/traccar"]
    D --> E["PostgreSQL de FleetTrack"]
```

Traccar mantiene su almacenamiento H2 en `/opt/traccar/data`. El reenvío se autentica con `X-Fleet-Key`, suministrado por configuración del entorno. La confirmación que permite retirar una lectura de la cola se consulta en [el backend](../../backend/README.md) después de guardar la posición en PostgreSQL.

Las posiciones enviadas por Driver GPS por OsmAnd incluyen el atributo numérico `fleetSpeedMeasured` (0 o 1). El reenvío en JSON lo conserva para que FleetTrack distinga una velocidad ausente de un cero medido, aunque el campo de velocidad usado en el transporte sea 0 en ambos casos.
