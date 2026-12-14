# PostgreSQL y PostGIS

El [Dockerfile](Dockerfile) usa PostgreSQL 16 con PostGIS 3.5. FleetTrack guarda aquí organizaciones, inventario, telemetría, estados y reconstrucciones. PostgreSQL conserva los datos en un volumen y el backend aplica las migraciones al arrancar.

```mermaid
flowchart LR
    A["Backend"] -->|"JDBC y Flyway"| B["PostgreSQL + PostGIS"]
    B --> C["Volumen persistente"]
    B -->|"Telemetría e historial"| A
```

La conexión de la aplicación usa el servicio interno `postgres` en el puerto `5432`. El esquema, los índices, el diagrama de entidades y la consulta de ejemplo para DBeaver están en [DataBase.md](../../DataBase.md). Consulta las [variables de Compose](../../docker-compose.yml) para la configuración local.
