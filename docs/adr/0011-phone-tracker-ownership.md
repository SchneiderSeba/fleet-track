# ADR 0011 · Identidad estable del teléfono GPS

## Decisión

V20 registra la propiedad de cada inscripción de Driver GPS por organización, ID de cuenta e ID del navegador. La cola nueva de IndexedDB utiliza esa misma identidad de cuenta. El servidor comprueba el registro en toda acción de telemetría y registra la revocación con actor y fecha. El endpoint anterior deja de aceptar escrituras: un frontend almacenado antes de V20 debe actualizarse al volver a tener conexión.

Un navegador que presenta su identificador anterior puede conservar el ID de Traccar si el historial de asignaciones identifica a la cuenta actual como único titular y el dispositivo no tiene propietario registrado ni está revocado. Si falta esa prueba se conserva intacto el historial anterior y la nueva inscripción no desplaza un tracker ya asignado. Es independiente del cambio de contraseña o la revocación de sesiones generales.

## Consecuencias

Conservar el ID de Traccar no prueba la propiedad de filas antiguas de almacenamiento local: las filas tenían un correo, no un propietario inmutable. No se leen como datos de la cuenta activa, no se borran ni se reenvían. No se promete recuperar automáticamente esas filas. Para desplegar con datos reales, conviene sincronizar primero las colas antiguas verificadas y comprobar el historial antes y después.

La revocación cierra el vínculo vigente a la hora del servidor; las posiciones confirmadas y los intervalos previos siguen disponibles. Un cierre de jornada pertenece a la cuenta y no depende del derecho de ese tracker a enviar telemetría. La suite del navegador y la prueba HTTP con datos sintéticos verifican ambos límites sin usar ubicaciones reales.
