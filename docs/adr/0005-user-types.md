# ADR 0005 · Una cuenta por usuario

FleetTrack distingue dos tipos de cuenta en `users`. `ADMIN` usa la plataforma de control y administración. `DRIVER` comparte su GPS y accede a sus viajes. Las asignaciones de vehículos y viajes referencian la cuenta del conductor dentro de su organización.

La migración deshabilita las antiguas cuentas `OPERATOR`. Para reactivar una, un administrador elige su tipo y estado en **Administration → Users**. La sesión debe seguir correspondiendo a la cuenta activa para acceder a la API y al WebSocket.

El directorio antiguo contiene fichas por nombre sin un identificador común con las cuentas. Se conserva como archivo de solo lectura y muestra el nombre anterior al editar un vehículo con esa referencia. El administrador selecciona la cuenta correspondiente cuando pueda identificarla.
