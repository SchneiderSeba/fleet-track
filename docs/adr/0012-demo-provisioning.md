# ADR 0012: Separar la demo del alta de administradores

**Estado:** implementado, pendiente de despliegue en el piloto.

## Decisión

El modo por defecto no siembra credenciales. La demo es una opción explícita
solo para datos sintéticos. Producción rechaza identidades integradas de demo,
credenciales de ejemplo y sus sesiones cuando corresponde. El provisionamiento
del administrador inicial es explícito y optativo; un marcador transaccional
evita recrear o restablecer la cuenta tras reiniciar. El marcador no almacena
contraseñas ni depende de que la cuenta siga existiendo.

## Consecuencias

Se preservan los usuarios y su historial, además de la organización y flota que
referencian el simulador y las migraciones anteriores. El despliegue requiere
verificar un administrador nominal y usuarios de conductor antes del cambio.
Se mantiene la frontera pública del frontend y el canal autenticado entre
servicios. La prueba de restauración con datos sintéticos no reemplaza la
restauración aislada de una copia del piloto.
