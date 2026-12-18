# PostgreSQL y PostGIS

El [Dockerfile](Dockerfile) usa PostgreSQL 16 con PostGIS 3.5. FleetTrack guarda aquí organizaciones, inventario, telemetría, estados y reconstrucciones. PostgreSQL conserva los datos en un volumen y el backend aplica las migraciones al arrancar.

```mermaid
flowchart LR
    A["Backend"] -->|"JDBC y Flyway"| B["PostgreSQL + PostGIS"]
    B --> C["Volumen persistente"]
    B -->|"Telemetría e historial"| A
```

La conexión de la aplicación usa el servicio interno `postgres` en el puerto `5432`. El esquema, los índices, el diagrama de entidades y la consulta de ejemplo para DBeaver están en [DataBase.md](../../DataBase.md). Consulta las [variables de Compose](../../docker-compose.yml) para la configuración local.

## Persistencia del despacho

La migración Flyway V10 añade la marca de cancelación, la versión y el índice de horarios por vehículo en `trips`, más la tabla `trip_dispatch_changes` con actor y plan anterior/nuevo. El backend bloquea la fila de la organización durante los cambios de despacho; la migración conserva los planes y estados existentes. No requiere instalar extensiones adicionales.

## Consultas de reproducción

La migración V11 añade un índice de ventana por dispositivo en `reconstruction_attempts` para las consultas de intentos vigentes y reemplazados. Las posiciones GPS y las estimaciones siguen en tablas distintas. El índice no recalcula ni borra intentos anteriores.

## V12: teléfono y vehículo

`phone_vehicle_links` guarda la asignación automática por organización y por intervalo de captura. Los índices parciales permiten un solo vínculo activo por teléfono y por vehículo; la aplicación serializa los cambios de asignación. `vehicle_device_periods` combina esos intervalos con el vehículo original de cada dispositivo, restando los intervalos vinculados de su historial independiente. La migración no mueve posiciones existentes ni sobrescribe asignaciones manuales de `devices`.

V13 agrega `simulator_slots`: registro de origen, generación y estado de retiro del dispositivo simulado. No borra datos al migrar; conserva los identificadores retirados para descartar reenvíos viejos y mantener solicitudes de limpieza pendientes entre reinicios.

### V14: paradas de viajes

`trip_stops` guarda hasta 25 ubicaciones ordenadas por viaje y registra de forma separada la resolución, su hora y el motivo obligatorio de omisión. Las notas JSON anteriores no se convierten en paradas con coordenadas inventadas. La estimación en ruta es calculada al consultar y no altera la telemetría.

### V15: fotos de Administración

La migración V15 añade una foto opcional normalizada y un identificador de revisión
a cada flota, vehículo, dispositivo y usuario existente. Ambos campos son nulos
para registros sin foto. Borrar el recurso elimina su foto en la misma operación.

### V16: alertas operativas

Los umbrales de `operational_alert_rules` son independientes por organización.
`operational_incidents` conserva la última observación válida, el primer
reconocimiento y el motivo de cierre. El índice parcial permite un solo
incidente abierto por organización, regla y dispositivo o viaje. Una evaluación
serializada con bloqueo transaccional evita duplicados entre réplicas; el
historial no bloquea la baja de un activo. La migración no modifica
viajes ni observaciones GPS existentes.

## Inventario, equipos y compras (V17–V19)

V17 incorpora catálogo, ubicaciones por depósito o vehículo, saldos y movimientos auditables. `inventory_change` bloquea el artículo antes de modificar el saldo: los traslados son atómicos y no se permiten cantidades negativas. La valoración media se transfiere con el stock y no se inventa un precio cuando falta.

V18 incorpora series y entregas; un índice parcial impide dos asignaciones activas para el mismo equipo. La devolución dañada no repone stock. V19 incorpora proveedores, pedidos, recepciones idempotentes por pedido y UUID, y alertas de stock con un único incidente abierto por artículo y organización. Las tres migraciones son aditivas.

V20 añade `phone_trackers`: el registro de un teléfono relaciona organización, cuenta, navegador e ID de Traccar, guarda alta y revocación y conserva referencias históricas. No se rellenan los propietarios de dispositivos anteriores por coincidencia de correo ni se reescriben posiciones.

V21 añade `users.session_version` (entero positivo, valor inicial 1). La revisión
se incrementa en la misma operación que modifica credenciales, correo, rol o
desactiva una cuenta; la revocación manual también la incrementa y se audita.
La migración no cambia contraseñas, posiciones ni jornadas.

V22 agrega `fleet_admin_bootstrap`, un marcador transaccional por organización
independiente de la fila del administrador. Permite conservar la decisión de alta
aunque se borre o renombre la cuenta. La migración no modifica usuarios existentes.
Para el piloto, verificá una [restauración aislada](../../docs/DEPLOYMENT_SECURITY.md)
antes de incorporar documentos reales.

V23 conserva el mensaje original en `telemetry_inbox` y añade el payload GPS
normalizado, contador de intentos, hora del próximo intento, motivo y cuarentena.
No borra ni modifica posiciones existentes. Los eventos antiguos pendientes
se normalizan al procesar; solo los pendientes elegibles entran en el índice de
reintento. Los rechazados se conservan para diagnóstico y no se marcan procesados.

V24 añade a `work_shifts` la recepción del cierre, el indicador de permiso GPS y los metadatos de revisión y pago. Las jornadas existentes quedan sin revisar ni marcar como pagadas; las correcciones anteriores siguen conservando los horarios declarados. V25 añade el indicador nullable `gps_positions.speed_measured` sin reescribir los datos del GPS.

V26 añade índices para paginar las jornadas por organización o por conductor y, de forma separada, encontrar las correcciones por jornada en orden cronológico.

V27 usa activadores de inserción sobre `gps_positions` y `signal_events` para escribir marcas deduplicadas en `reconstruction_work`. La cola y los cursores de conciliación sobreviven a reinicios; `reconstruction_sync_work` conserva el trabajo de pérdida explícita que todavía espera sincronización. El alcance se limita al dispositivo y los índices permiten buscar posiciones vecinas y estimados activos sin barrer el histórico en el ciclo rápido.

V28 guarda revisiones por organización, tema y dispositivo en
`fleet_change_revisions`. Se actualizan en la misma transacción del cambio
y permiten consolidar avisos entre varias instancias sin leer el historial
GPS. Al borrar un dispositivo se eliminan sus contadores y se emite un
cambio general de la organización.

V29 añade índices de despacho por organización/conductor, fecha e ID, además de un índice de ventana GPS para viajes cerrados. `trip_history_revision` registra cambios por viaje cerrado; no almacena ni duplica los puntos GPS.
