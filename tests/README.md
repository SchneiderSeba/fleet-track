# Prueba de integración GPS

[phone_gps.py](integration/phone_gps.py) recorre la API desde el registro del teléfono hasta el historial de la flota. Valida ambos roles, envía posiciones de ejemplo, espera su confirmación y comprueba la deduplicación y el orden del recorrido.

```mermaid
flowchart LR
    A["Sesiones DRIVER y ADMIN"] --> B["Validación de permisos"]
    B --> C["Registro y envío de puntos"]
    C --> D["Confirmación y reenvío"]
    D --> E["Consulta del historial como ADMIN"]
```

Con los servicios locales iniciados, ejecuta desde la raíz:

```sh
python tests/integration/phone_gps.py
```

La [definición de CI](../.github/workflows/ci.yml) levanta los contenedores, carga una [segunda organización de prueba](integration/trip_organizations.sql) y recoge los logs en caso de fallo. La prueba registra un dispositivo, escribe posiciones y comprueba la asignación y el ciclo de un viaje. Con `FLEET_TEST_CROSS_ORG=1` comprueba también el aislamiento entre organizaciones. Usa un entorno local o de CI para estas comprobaciones.


`python3 tests/integration/fleet_records.py` verifica la ficha, los archivos, las asignaciones y los permisos.
Ejecuta contra un entorno de prueba. Con `FLEET_TEST_CROSS_ORG=1` y la segunda organización cargada, también comprueba que otro administrador no puede leer ni modificar los registros.

`python3 tests/integration/trip_efficiency.py` verifica las comparaciones de viajes, las jornadas solapadas, la separación de costes, el avance y los permisos.
Carga antes `tests/integration/trip_organizations.sql` y `tests/integration/trip_efficiency.sql` en la base de pruebas; CI lo realiza automáticamente. No ejecutes estas semillas en producción.
