# Redis Streams

El [Dockerfile](Dockerfile) arranca Redis con persistencia AOF. Spring Boot escribe en el stream `fleettrack:positions` después de aceptar un mensaje en la bandeja de entrada de PostgreSQL. El mensaje de Redis identifica el dispositivo y el evento. El procesador elimina esa entrada del stream después de procesarla.

```mermaid
flowchart LR
    A["Backend recibe telemetría"] --> B["PostgreSQL guarda el evento"]
    B --> C["Redis recibe el aviso"]
    C --> D["Procesador"]
    B -->|"Consulta periódica de pendientes"| D
    D --> E["PostgreSQL guarda la posición"]
```

La bandeja de entrada conserva los eventos pendientes si Redis está inaccesible. El [backend](../../backend/README.md) confirma al emisor tras la persistencia en PostgreSQL. El [archivo de Compose](../../docker-compose.yml) documenta la red interna y el volumen `/data`.
