# Operar FleetTrack sin cuentas de demo

## Antes del merge a producción

1. Desde el panel actual, creá un administrador nominal con acceso al entorno
   y una contraseña única. Comprobá su acceso en un navegador independiente,
   sin cerrar la sesión administrativa actual. Creá o renombrá cuentas de
   conductor conservando sus IDs y asignaciones; verificá cada cuenta necesaria.
   Los correos integrados de demo y las contraseñas de ejemplo no podrán iniciar
   sesión después de desplegar V22, aunque sus filas siguen intactas. Si una
   cuenta antigua se renombró, revisá sus credenciales y revocá sesiones desde
   **Administration → Users**.
2. En Railway, usá `FLEET_DEPLOYMENT_MODE=production` o dejalo sin definir.
   Comprobá que JWT, Traccar, clave interna y PostgreSQL usen valores propios,
   sincronizados entre servicios. No leas ni publiques sus valores en registros
   o tickets. El backend se niega a arrancar con los valores de ejemplo conocidos.
   `FLEET_PASSWORD` y `FLEET_DRIVER_PASSWORD` ya no crean ni rotan usuarios en
   producción; retiralas una vez confirmada la transición.
3. En **Networking**, verificá que solo el frontend tenga un dominio público.
   Backend, PostgreSQL, Redis, Traccar, reconstrucción y simulador se comunican
   por red privada. Comprobá también que no haya proxies TCP públicos. Conservá el bloqueo de `/internal/` del proxy y las claves
   internas; el tráfico público no debe llegar directamente a esos servicios.
4. Generá una copia protegida de PostgreSQL, y restaurala **en un entorno
   aislado**, sin reemplazar producción. Comprobá salud, migraciones, acceso
   administrativo, recuentos de flotas y usuarios, y una consulta de historial
   de muestra. Registrá fecha, entorno, quién controla la cuenta administrativa y
   resultado antes de incorporar documentos reales.

## Arranque de una base nueva sin administrador

Si todavía no hay una cuenta administrativa utilizable, configurá temporalmente
`FLEET_BOOTSTRAP_ADMIN_EMAIL` y `FLEET_BOOTSTRAP_ADMIN_PASSWORD` en los secretos
del backend. Elegí un correo nominal y una contraseña aleatoria de 16–72 bytes
UTF-8. El arranque crea esa cuenta ADMIN una sola vez en la organización inicial
(Dublin Operations, identificador histórico `demo`). Verificá su acceso y quitá
ambas variables. Reiniciar después de cambiar o eliminar la cuenta no la
recreará ni restablecerá su contraseña. Para una base que ya tiene un
administrador válido, no configures estas variables.

La demo solo se activa con `FLEET_DEPLOYMENT_MODE=demo` en un entorno aislado
con datos sintéticos. No apuntes dos modos al mismo volumen fuera de una prueba
de migración descartable. El nombre interno `demo` se conserva en producción
por compatibilidad con los datos y el simulador; no habilita cuentas de demo.
