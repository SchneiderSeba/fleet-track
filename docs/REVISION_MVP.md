# FleetTrack · Revisión del MVP

18 de diciembre de 2026 · [Versión de GitHub revisada](https://github.com/SchneiderSeba/fleet-track/tree/63a175648bfcd1fe9c35ec25abf9272d862650ab)

## Decisión de producto

Priorizaría un piloto de despacho y seguimiento que permita explicar qué pasó en cada viaje y cerrar las horas con el conductor. Antes de ampliar el acceso a datos personales, resolvería la identidad del teléfono y la revocación de sesiones. Antes de liquidar dinero, resolvería las diferencias entre trabajo registrado, aprobado y pagado.

La rama remota ya contiene inventario, equipos y compras (17–19). Siguen pendientes los puntos 11–16 y la prueba física de recuperación móvil del punto 6. La revisión es estática. Incluye código, esquema hasta V19, documentación y definición de CI. No se ejecutaron pruebas, mediciones de carga, escaneos de dependencias ni comprobaciones de producción. Las prioridades indican impacto potencial y urgencia para el piloto. Las referencias apuntan a la revisión analizada.

## 1. Seguridad, privacidad y continuidad

✅ indica que el cambio está implementado. Las verificaciones en campo y otras tareas pendientes se indican aparte.

No identifiqué evidencia suficiente para afirmar que exista una vulnerabilidad crítica explotable. Tampoco se puede certificar la seguridad del despliegue a partir del repositorio. Estos son los riesgos que atendería primero.

### ✅ Alta · La identidad GPS depende de un correo editable

[PhoneGps.java:41](https://github.com/SchneiderSeba/fleet-track/blob/63a175648bfcd1fe9c35ec25abf9272d862650ab/backend/src/main/java/ie/fleettrack/PhoneGps.java#L41), [main.tsx:344](https://github.com/SchneiderSeba/fleet-track/blob/63a175648bfcd1fe9c35ec25abf9272d862650ab/frontend/src/main.tsx#L344), [phoneOutbox.ts:21](https://github.com/SchneiderSeba/fleet-track/blob/63a175648bfcd1fe9c35ec25abf9272d862650ab/frontend/src/phoneOutbox.ts#L21) y [Administration.java:177](https://github.com/SchneiderSeba/fleet-track/blob/63a175648bfcd1fe9c35ec25abf9272d862650ab/backend/src/main/java/ie/fleettrack/Administration.java#L177).

El backend calcula el dispositivo con organización, correo y navegador. El móvil selecciona su cola persistente por correo. Si se corrige un correo con posiciones pendientes, la siguiente sesión abre otra cola. Si otra cuenta reutiliza el correo en el mismo navegador, puede recuperar datos pendientes de la anterior. La comprobación de dispositivo en PhoneGps valida organización e identificador, sin una relación explícita de propiedad con el usuario.

- Usar un identificador estable de cuenta y organización en la cola y un registro de dispositivos con propietario, fecha de alta y revocación. Mantener el ID de Traccar y el historial de asignaciones existentes.
- Migrar la cola antigua únicamente cuando pueda comprobarse su propietario. Si hay ambigüedad, conservarla pendiente de revisión sin reenviarla.
- **Cierre** — Cambiar el correo con lecturas pendientes y comprobar que la misma persona puede sincronizarlas una vez. Una segunda cuenta que reciba ese correo en el mismo teléfono debe empezar con su propia cola.

**Seguimiento:** V20 implementa este cambio. Las colas antiguas sin propietario verificable permanecen en el navegador; ver el [ADR de identidad del GPS](adr/0011-phone-tracker-ownership.md).

### ✅ Alta · El cambio de contraseña deja sesiones anteriores activas

[Auth.java:81](https://github.com/SchneiderSeba/fleet-track/blob/63a175648bfcd1fe9c35ec25abf9272d862650ab/backend/src/main/java/ie/fleettrack/Auth.java#L81), [AccountAccess.java:13](https://github.com/SchneiderSeba/fleet-track/blob/63a175648bfcd1fe9c35ec25abf9272d862650ab/backend/src/main/java/ie/fleettrack/AccountAccess.java#L13) y [LiveUpdates.java:54](https://github.com/SchneiderSeba/fleet-track/blob/63a175648bfcd1fe9c35ec25abf9272d862650ab/backend/src/main/java/ie/fleettrack/LiveUpdates.java#L54).

El control actual comprueba usuario, organización, correo, rol y estado activo, tanto en HTTP como en el canal en vivo. Si solo cambia la contraseña, la sesión previa sigue cumpliendo las comprobaciones hasta el vencimiento del token de una hora. Una baja seguida de reactivación también puede devolver validez a una sesión anterior.

- Añadir una versión de sesión por usuario y renovarla al cambiar contraseña, revocar sesiones o desactivar la cuenta. Validarla en el mismo control compartido.
- Coordinar la reautenticación durante jornadas largas. [Phone.tsx:82](https://github.com/SchneiderSeba/fleet-track/blob/63a175648bfcd1fe9c35ec25abf9272d862650ab/frontend/src/Phone.tsx#L82) pide iniciar sesión de nuevo al recibir un error de autorización. Medir cuánto tiempo queda el panel sin posiciones recientes y conservar siempre las lecturas pendientes.
- **Cierre** — La sesión anterior pierde acceso HTTP y el canal en vivo se cierra en su próxima validación. Al volver a entrar, se recupera exclusivamente la cola del titular.

**Seguimiento:** V21 incorpora la revocación en HTTP y en el canal en vivo, incluida la acción de Administración. El ensayo local cerró el WebSocket anterior en 3,5 s y la prueba de almacenamiento recuperó la cola del titular después de un 401. Sigue pendiente medir en un teléfono físico el intervalo real sin posiciones recientes.

### ✅ Alta condicionada al despliegue · Cuentas automáticas de demostración

[Telemetry.java:39](https://github.com/SchneiderSeba/fleet-track/blob/63a175648bfcd1fe9c35ec25abf9272d862650ab/backend/src/main/java/ie/fleettrack/Telemetry.java#L39), [Compose](https://github.com/SchneiderSeba/fleet-track/blob/63a175648bfcd1fe9c35ec25abf9272d862650ab/docker-compose.yml#L50) y [Nginx:14](https://github.com/SchneiderSeba/fleet-track/blob/63a175648bfcd1fe9c35ec25abf9272d862650ab/frontend/nginx.conf.template#L14).

El arranque intenta crear cuentas de demo en cada entorno. Una cuenta inicial eliminada o renombrada puede reaparecer al reiniciar. Como la inserción ignora conflictos, cambiar la variable de contraseña tampoco rota una cuenta ya creada. Compose define valores locales conocidos. Se desconoce qué valores y dominios están activos en Railway.

- Habilitar la carga de demo solo con una opción explícita, separar el alta inicial del administrador y verificar que producción rechace valores de ejemplo. Mantener solo el frontend público y el canal interno autenticado. Nginx ya bloquea la ruta interna y limita el login.
- **Cierre** — Reiniciar el entorno piloto sin recrear cuentas de demo. Registrar quién controla la cuenta inicial y comprobar la restauración de una copia antes de incorporar documentos reales.

**Seguimiento:** V22 separa la demo del arranque seguro y habilita un administrador nominal de alta única. Las cuentas de ejemplo no se crean ni se autentican en producción; se conserva su historial. Para el piloto quedan la confirmación del administrador, el aislamiento de red y la restauración de una copia según la [guía de despliegue](DEPLOYMENT_SECURITY.md).

### ✅ Alta operativa · Un evento defectuoso puede retrasar la flota completa

[Telemetry.java:135](https://github.com/SchneiderSeba/fleet-track/blob/63a175648bfcd1fe9c35ec25abf9272d862650ab/backend/src/main/java/ie/fleettrack/Telemetry.java#L135) y [procesamiento de la cola:213](https://github.com/SchneiderSeba/fleet-track/blob/63a175648bfcd1fe9c35ec25abf9272d862650ab/backend/src/main/java/ie/fleettrack/Telemetry.java#L213).

La entrada valida coordenadas, identidad y validez. Otras conversiones, como hora y secuencia, se hacen al procesar. Si una conversión falla sistemáticamente, el bucle de Redis se interrumpe y el recorrido de pendientes en PostgreSQL puede volver a fallar en la misma fila. El siguiente ciclo vuelve a empezar por los eventos antiguos. El resultado posible es un mapa atrasado para varias organizaciones.

- Validar y normalizar al entrar. Aislar el error por evento, registrar intentos y próxima ejecución, apartar los inválidos con motivo y mantenerlos disponibles para revisión. No emitir confirmación de persistencia de una posición inválida.
- **Cierre** — Ante un evento inválido seguido de lecturas válidas de dos organizaciones, ambas flotas avanzan. Un reinicio conserva el diagnóstico y los reintentos no duplican posiciones.

**Seguimiento:** V23 valida y aísla los eventos por escrito en el inbox de PostgreSQL, conserva los reintentos y muestra diagnósticos sin ubicación por organización. Un mensaje inválido no cuenta como posición confirmada.

## 2. Integridad de los datos y lógica del negocio

**Estado:** visitas, revisión de jornadas y clasificación del movimiento por velocidad GPS están integradas en `main`. Siguen pendientes la idempotencia de movimientos manuales y la recuperación de equipos tras una baja.

| Prioridad | Situación observada | Cambio y resultado esperado |
| --- | --- | --- |
| ✅ Alta antes de facturar | [TripHistory:66](https://github.com/SchneiderSeba/fleet-track/blob/63a175648bfcd1fe9c35ec25abf9272d862650ab/backend/src/main/java/ie/fleettrack/TripHistory.java#L66) cuenta el JSON de notas, mientras [TripStops:69](https://github.com/SchneiderSeba/fleet-track/blob/63a175648bfcd1fe9c35ec25abf9272d862650ab/backend/src/main/java/ie/fleettrack/TripStops.java#L69) guarda las visitas en otra tabla. [La comparación](https://github.com/SchneiderSeba/fleet-track/blob/63a175648bfcd1fe9c35ec25abf9272d862650ab/frontend/src/TripEfficiency.tsx#L103) enfrenta ese número con detenciones por GPS. | Usar las filas de trip_stops para las visitas previstas, visitadas, omitidas y pendientes. Separar las detenciones físicas. Con tres destinos, cero notas y dos confirmaciones, mostrar 2 de 3. Para viajes antiguos sin detalle, indicar que faltan datos. |
| Alta para stock real | [Inventory:122](https://github.com/SchneiderSeba/fleet-track/blob/63a175648bfcd1fe9c35ec25abf9272d862650ab/backend/src/main/java/ie/fleettrack/Inventory.java#L122) registra dos movimientos atómicos en un traslado, pero la orden manual carece del identificador de operación que sí usa [Purchasing:108](https://github.com/SchneiderSeba/fleet-track/blob/63a175648bfcd1fe9c35ec25abf9272d862650ab/backend/src/main/java/ie/fleettrack/Purchasing.java#L108). Tras perder la respuesta, repetir la acción puede duplicar el movimiento. | Crear una operación única por organización y UUID, conservarlo en el formulario hasta confirmar y vincular ambas filas a esa operación. Una repetición idéntica devuelve el resultado previo. Con contenido distinto se rechaza. |
| Alta para bajas | [EquipmentController:130](https://github.com/SchneiderSeba/fleet-track/blob/63a175648bfcd1fe9c35ec25abf9272d862650ab/backend/src/main/java/ie/fleettrack/EquipmentController.java#L130) requiere al conductor para devolver el equipo. [Administration:168](https://github.com/SchneiderSeba/fleet-track/blob/63a175648bfcd1fe9c35ec25abf9272d862650ab/backend/src/main/java/ie/fleettrack/Administration.java#L168) permite desactivar su acceso aunque haya material asignado. | Permitir que ADMIN registre recuperación física, pérdida o daño con evidencia y motivo tras la baja. Conservar la custodia anterior y reponer saldo solo una vez cuando proceda. No hacer depender la revocación de la entrega. |
| ✅ Alta antes de pagar | [Phone:201](https://github.com/SchneiderSeba/fleet-track/blob/63a175648bfcd1fe9c35ec25abf9272d862650ab/frontend/src/Phone.tsx#L201) abre la jornada antes del permiso GPS. [WorkHours:67](https://github.com/SchneiderSeba/fleet-track/blob/63a175648bfcd1fe9c35ec25abf9272d862650ab/backend/src/main/java/ie/fleettrack/WorkHours.java#L67) acepta una hora de cierre del móvil. [TripEfficiency:108](https://github.com/SchneiderSeba/fleet-track/blob/63a175648bfcd1fe9c35ec25abf9272d862650ab/backend/src/main/java/ie/fleettrack/TripEfficiency.java#L108) imputa el solapamiento con el viaje. | Mantener la jornada declarada y distinguirla de horas revisadas y pagadas. Señalar permiso denegado, horas anómalas y cierres tardíos para revisión. Separar el coste imputable a un viaje del tiempo remunerable de preparación y espera. |
| ✅ Media | [PhoneGps:111](https://github.com/SchneiderSeba/fleet-track/blob/63a175648bfcd1fe9c35ec25abf9272d862650ab/backend/src/main/java/ie/fleettrack/PhoneGps.java#L111) convierte velocidad ausente en cero. [Historial:185](https://github.com/SchneiderSeba/fleet-track/blob/63a175648bfcd1fe9c35ec25abf9272d862650ab/backend/src/main/java/ie/fleettrack/TripHistory.java#L185) requiere dos velocidades mayores a 3 km/h para sumar movimiento y [eficiencia:82](https://github.com/SchneiderSeba/fleet-track/blob/63a175648bfcd1fe9c35ec25abf9272d862650ab/backend/src/main/java/ie/fleettrack/TripEfficiency.java#L82) usa una para sumar distancia. | Conservar si la velocidad fue medida. Clasificar una vez cada intervalo en movimiento, detenido, transición o desconocido. Un teléfono sin velocidad puede estar circulando. Revisar una ruta con arranques y frenadas antes de usar el indicador para comparar personas. |

## 3. Rendimiento y eficiencia

**Jornadas:** paginación y carga de detalles bajo demanda implementadas y verificadas con 205 registros de prueba.

**Reconstrucción GPS:** V27 registra el trabajo al guardar posiciones y eventos; solo recalcula los intervalos vecinos, preserva los estimados reemplazados y concilia el histórico por lotes. Se verificó localmente con lecturas tardías. La prueba de carga de 100 vehículos sigue pendiente.

**Panel en vivo:** V28 agrupa avisos de cambio por organización, conserva la caducidad de sesiones y deja de renovar vehículos y analítica en pantallas que no los muestran. Los estados de conexión envejecen aunque no llegue ningún evento.

**Viajes e historial:** V29 filtra y pagina los viajes en el servidor, con los activos fijos en el tablero. Los viajes cerrados solo vuelven a descargar el historial si cambió su revisión. Medición local sin compresión: 173.309 B para la lista de 360 viajes frente a 12.002 B en una página; 333.825 B para la ruta de 1.800 puntos frente a 69 B al comprobar su revisión. No son mediciones de producción.

El [objetivo inicial](https://github.com/SchneiderSeba/fleet-track/blob/63a175648bfcd1fe9c35ec25abf9272d862650ab/ROADMAP.md#L10) abarca hasta 100 vehículos. Estos son costes deducidos del código. El tiempo real depende del volumen, la red y los planes de consulta.

| Prioridad | Evidencia | Primer cambio y medida |
| --- | --- | --- |
| ✅ Alta | [WorkHours:25](https://github.com/SchneiderSeba/fleet-track/blob/63a175648bfcd1fe9c35ec25abf9272d862650ab/backend/src/main/java/ie/fleettrack/WorkHours.java#L25) ejecuta una consulta general y dos por jornada. Con 200 filas son 401 consultas de negocio por actualización. [WorkHours.tsx:11](https://github.com/SchneiderSeba/fleet-track/blob/63a175648bfcd1fe9c35ec25abf9272d862650ab/frontend/src/WorkHours.tsx#L11) repite cada 15 segundos. | Devolver resumen paginado y cargar detalles al abrirlos, o agrupar pulsos y correcciones por lote. Objetivo de una a tres consultas por página independientemente del número de filas, excluida la autenticación. |
| ✅ Alta | [Tracking:172](https://github.com/SchneiderSeba/fleet-track/blob/63a175648bfcd1fe9c35ec25abf9272d862650ab/backend/src/main/java/ie/fleettrack/Tracking.java#L172) busca pérdidas y recalcula intervalos con lag sobre viajes y posiciones históricas cada tres segundos tras terminar el ciclo previo. El límite de cuatro se aplica al envío de reconstrucciones, después del cálculo. | Registrar qué dispositivos e intervalos cambiaron al persistir lecturas. Recalcular los vecinos de cada punto tardío y conciliar el histórico por lotes fuera del ciclo rápido. Medir duración del ciclo y antigüedad del pendiente más viejo. |
| ✅ Media | [LiveUpdates:54](https://github.com/SchneiderSeba/fleet-track/blob/63a175648bfcd1fe9c35ec25abf9272d862650ab/backend/src/main/java/ie/fleettrack/LiveUpdates.java#L54) verifica cada cliente y envía refresh cada 3,5 segundos incluso sin cambios. [main.tsx:408](https://github.com/SchneiderSeba/fleet-track/blob/63a175648bfcd1fe9c35ec25abf9272d862650ab/frontend/src/main.tsx#L408) vuelve a solicitar vehículos y consulta analítica cada ocho segundos en todas las pantallas. | Enviar avisos agrupados solo a la organización con cambios. Mantener caducidad de sesión y actualización de estados por tiempo. Pedir analítica solo donde se muestra. Comparar solicitudes y bytes por minuto con diez paneles sin actividad. |
| ✅ Media | [Trips:69](https://github.com/SchneiderSeba/fleet-track/blob/63a175648bfcd1fe9c35ec25abf9272d862650ab/backend/src/main/java/ie/fleettrack/Trips.java#L69) devuelve la lista completa con última posición. [Trips.tsx:115](https://github.com/SchneiderSeba/fleet-track/blob/63a175648bfcd1fe9c35ec25abf9272d862650ab/frontend/src/Trips.tsx#L115) la filtra en el navegador cada cinco segundos. [TripHistory.tsx:37](https://github.com/SchneiderSeba/fleet-track/blob/63a175648bfcd1fe9c35ec25abf9272d862650ab/frontend/src/TripHistory.tsx#L37) repite incluso viajes terminados, con hasta 20.000 puntos. | Filtrar y paginar en servidor. Mantener visibles los activos y refrescar los cerrados al recibir datos tardíos o correcciones. Medir tamaño de respuesta y latencia del percentil 95 con un mes de historial. |

**Prueba de capacidad propuesta.** Comparar 10, 50 y 100 vehículos con igual frecuencia y con uno y treinta días de historial. Como referencia de dimensionamiento, 100 vehículos durante ocho horas con una lectura cada cinco segundos producen 576.000 posiciones diarias. Registrar atraso desde captura hasta mapa, tiempo de recuperación offline, filas leídas, CPU y crecimiento de PostgreSQL. Medir por separado la cola durante un corte y el flujo normal.

## 4. Legibilidad, duplicación y responsabilidades

Mantendría un único backend Spring organizado por módulos. Las primeras extracciones se justifican por reglas que ya divergen.

1. **Telemetría y arranque.** [Telemetry.java](https://github.com/SchneiderSeba/fleet-track/blob/63a175648bfcd1fe9c35ec25abf9272d862650ab/backend/src/main/java/ie/fleettrack/Telemetry.java#L24) mezcla cuentas iniciales, ciclo del simulador, recepción de Traccar y procesamiento. Extraer la inicialización de demo y el consumidor de eventos. Dejar en el controlador la validación del contrato y la respuesta.
2. **Viajes.** [Tracking.java](https://github.com/SchneiderSeba/fleet-track/blob/63a175648bfcd1fe9c35ec25abf9272d862650ab/backend/src/main/java/ie/fleettrack/Tracking.java#L23) combina consultas, simulación, auditoría y llamadas al reconstructor. Extraer un servicio de auditoría independiente que puedan usar administración, compras e inventario. Crear una función pura para clasificar intervalos y compartir su resultado entre historial y eficiencia. Mantener los umbrales en un solo lugar.
3. **Inventario.** [Inventory:166](https://github.com/SchneiderSeba/fleet-track/blob/63a175648bfcd1fe9c35ec25abf9272d862650ab/backend/src/main/java/ie/fleettrack/Inventory.java#L166), [Purchasing:129](https://github.com/SchneiderSeba/fleet-track/blob/63a175648bfcd1fe9c35ec25abf9272d862650ab/backend/src/main/java/ie/fleettrack/Purchasing.java#L129) y [EquipmentController:181](https://github.com/SchneiderSeba/fleet-track/blob/63a175648bfcd1fe9c35ec25abf9272d862650ab/backend/src/main/java/ie/fleettrack/EquipmentController.java#L181) llaman a la misma función SQL con distintos identificadores de actor y tratamiento de errores. Centralizar la llamada y los errores en un adaptador tipado. Mantener el bloqueo y las garantías de saldo en PostgreSQL.
4. ✅ **Interfaz.** [main.tsx](https://github.com/SchneiderSeba/fleet-track/blob/63a175648bfcd1fe9c35ec25abf9272d862650ab/frontend/src/main.tsx#L49) agrupa inicio de sesión, navegación, mapa, simulación y conexión. Extraer las pantallas al modificarlas. En [WorkHours.tsx](https://github.com/SchneiderSeba/fleet-track/blob/63a175648bfcd1fe9c35ec25abf9272d862650ab/frontend/src/WorkHours.tsx#L11), separar formulario, fila y petición. Sustituir mapas de campos sin tipo por contratos explícitos en [WorkHours.java](https://github.com/SchneiderSeba/fleet-track/blob/63a175648bfcd1fe9c35ec25abf9272d862650ab/backend/src/main/java/ie/fleettrack/WorkHours.java#L25). Tomar como referencia la división ya aplicada entre Phone, phoneOutbox y phoneSync.
   Implementado en `refactor/fleet-interface`: pantalla y navegación separadas, conexión en vivo aislada y Jornadas dividida en consultas, filas y formularios. La API de Jornadas usa respuestas tipadas sin cambiar rutas ni campos JSON.
5. **Cobertura continua.** El [flujo de CI](https://github.com/SchneiderSeba/fleet-track/blob/63a175648bfcd1fe9c35ec25abf9272d862650ab/.github/workflows/ci.yml#L14) ejecuta parte de la integración. Hay scripts de despacho, paradas, alertas, fotos e inventario que no aparecen en ese flujo. Incorporarlos con sus datos de preparación y separar los que requieran servicios distintos. El hecho de que estén en el repositorio no acredita su ejecución en cada push.

## 5. Entidades, relaciones y campos

Conservaría las claves compuestas por organización en viajes y existencias, la identidad de evento por dispositivo, las horas de captura y recepción independientes y la separación de mediciones y estimaciones. Son buenas bases para un MVP con varias empresas.

| Entidades | Revisión y decisión |
| --- | --- |
| users y employee_profiles | Mantener una sola cuenta con ADMIN o DRIVER y una ficha opcional. El correo es único globalmente en [V1](https://github.com/SchneiderSeba/fleet-track/blob/63a175648bfcd1fe9c35ec25abf9272d862650ab/backend/src/main/resources/db/migration/V1__fleettrack.sql#L3) y el login usa lower(email). Explicitar si una persona puede trabajar en dos empresas. Mientras se mantenga el login global, verificar colisiones y alinear unicidad y búsqueda por correo normalizado. Introducir membresías solo si surge esa necesidad. |
| devices, vehicles y phone_vehicle_links | [V12](https://github.com/SchneiderSeba/fleet-track/blob/63a175648bfcd1fe9c35ec25abf9272d862650ab/backend/src/main/resources/db/migration/V12__phone_vehicle_links.sql#L3) conserva periodos históricos y un único vínculo abierto, pero driver_user_id carece de clave foránea y device_id solo referencia el ID global. Auditar históricos y reforzar ambas relaciones con organización e ID aprovechando [V4](https://github.com/SchneiderSeba/fleet-track/blob/63a175648bfcd1fe9c35ec25abf9272d862650ab/backend/src/main/resources/db/migration/V4__trip_assignments.sql#L1). Mantener las cuentas históricas desactivadas. A medio plazo, separar el teléfono de respaldo del vehículo físico para evitar clasificar activos por el prefijo phone-. |
| work_shifts, work_pulses y work_corrections | [V7](https://github.com/SchneiderSeba/fleet-track/blob/63a175648bfcd1fe9c35ec25abf9272d862650ab/backend/src/main/resources/db/migration/V7__work_hours.sql#L1) garantiza una jornada abierta por usuario. Medir con planes reales índices para (organization_id, user_id, started_at), (organization_id, started_at) y (shift_id, id) en correcciones. Para el punto 12, conservar un cierre por empleado y periodo con sus líneas aprobadas. Registrar ajustes posteriores sin modificar el cierre original. |
| trips y trip_stops | Conservar el texto antiguo como notas, con nombre inequívoco en el contrato. Usar [V14](https://github.com/SchneiderSeba/fleet-track/blob/63a175648bfcd1fe9c35ec25abf9272d862650ab/backend/src/main/resources/db/migration/V14__trip_stops.sql#L1) para visitas. Reforzar que una llegada requiera una salida y que la salida tenga dispositivo cuando corresponda. Revisar filas antiguas antes de activar restricciones nuevas. |
| telemetry_inbox, gps_positions y adjuntos | [V1](https://github.com/SchneiderSeba/fleet-track/blob/63a175648bfcd1fe9c35ec25abf9272d862650ab/backend/src/main/resources/db/migration/V1__fleettrack.sql#L29) guarda el evento crudo y la posición normalizada. Definir retención por finalidad y medir volumen por tabla. [Tracking:94](https://github.com/SchneiderSeba/fleet-track/blob/63a175648bfcd1fe9c35ec25abf9272d862650ab/backend/src/main/java/ie/fleettrack/Tracking.java#L94) aún usa el JSON para trazas simuladas. Preservarlas antes de purgar. Los adjuntos en PostgreSQL son razonables durante el piloto si las copias y restauraciones cumplen los tiempos acordados. |
| inventory_movements y equipment_assignments | [V17](https://github.com/SchneiderSeba/fleet-track/blob/63a175648bfcd1fe9c35ec25abf9272d862650ab/backend/src/main/resources/db/migration/V17__fleet_inventory.sql#L35) registra actor en texto y [V18](https://github.com/SchneiderSeba/fleet-track/blob/63a175648bfcd1fe9c35ec25abf9272d862650ab/backend/src/main/resources/db/migration/V18__equipment.sql#L17) usa cuentas. Guardar actor_user_id, organización y una etiqueta histórica opcional. Asociar ambos lados de un traslado y su origen mediante un ID de operación. Conciliar saldos y series antes de cierres. |

Aplicar cambios mediante migraciones nuevas y compatibles. Antes de imponer claves, cuantificar huérfanos y resolver los casos ambiguos sin atribuirlos automáticamente a otra persona.

## 6. Negocio e infraestructura

**Cliente inicial sugerido.** Una empresa de reparto o servicio técnico con despacho central, varios conductores y necesidad de justificar visitas y horas. Validaría esta hipótesis con un piloto en la zona cubierta por el grafo vial. La precisión de las rutas sintéticas de Dublín no acredita resultados en otras zonas ni en teléfonos reales.

| Orden | Entrega | Cómo decidir si aporta valor |
| --- | --- | --- |
| 1 | Probar jornadas reales, incluida una de más de una hora, con pantalla bloqueada, pérdida de Internet, recarga y cambio de turno. Entregar un resumen por viaje con visitas, tiempos y tramos desconocidos. | Medir minutos sin posición reciente, lecturas recuperadas y consultas que el despachador resuelve sin llamar al conductor. Si el seguimiento con pantalla bloqueada es indispensable, evaluar un cliente móvil nativo o equipos conectados a Traccar. |
| 2 | Implementar disponibilidad y cierre de horas (11 y 12) junto con la devolución administrativa del punto 13. | Medir tiempo semanal de revisión, viajes reasignados por ausencias y equipos sin responsable tras bajas. |
| 3 | Añadir gastos y reintegros (15) y exportar horas aprobadas. Avanzar con liquidaciones y pagos (14 y 16) cuando se hayan validado las reglas con el cliente. | Medir duplicados, diferencias con la liquidación actual y horas de conciliación. Separar registro de pago de ejecución bancaria. |
| 4 | Completar el inventario existente con reparación, devolución a stock o baja definitiva de equipos dañados. | Medir material inmovilizado, diferencias de recuento y tiempo de reposición. |

**Infraestructura.** Mantendría un único proyecto Railway, frontend público y servicios privados separados. Conservaría PostgreSQL/PostGIS como registro definitivo, Traccar y LeuvenMapMatching como motores especializados. Apagaría el simulador fuera de demostraciones. Mediría el aporte de Redis, dado que [el consumidor](https://github.com/SchneiderSeba/fleet-track/blob/63a175648bfcd1fe9c35ec25abf9272d862650ab/backend/src/main/java/ie/fleettrack/Telemetry.java#L213) también consulta PostgreSQL cada ciclo. Antes de replicar el backend, asegurar que dos procesos no reclamen la misma reconstrucción. Separar el procesamiento en un worker solo si compite con la API por conexiones o tiempo de CPU. Priorizar una restauración ensayada y visibilidad del atraso de ingesta frente a nuevas piezas de infraestructura.

## 7. Integración de IA por valor comprobable

| Propuesta | Diseño mínimo | Evaluación |
| --- | --- | --- |
| Resumen de incidencias para el relevo | Generar primero una plantilla con incidentes abiertos, recuperados y viajes afectados. Probar un modelo que redacte a partir de esos campos con enlaces a los registros. | Comparar minutos de revisión y hechos incorrectos con la plantilla. Descartar el modelo si no mejora el resultado. |
| Lectura de comprobantes del punto 15 | Extraer fecha, proveedor, importe y moneda con OCR. Marcar campos dudosos y mostrar el original al administrador. Detectar duplicados mediante reglas. | Medir precisión por campo y tiempo hasta la aprobación. Mantener la aprobación del gasto en manos del usuario. |
| Mejora de ETA | Con suficientes viajes completos, estimar retraso por tramo, hora y día. Comparar contra el ETA actual en semanas posteriores al entrenamiento, con rutas conocidas y nuevas por separado. | Comparar error absoluto mediano y percentil 90 por horizonte. Conservar la estimación actual si faltan datos o la mejora es inconsistente. |

Para el primer piloto usaría datos agregados por organización y permisos aplicados por el backend. Evitaría enviar trazas GPS completas, documentos personales o credenciales a un modelo externo. Las reglas de asignación, saldos y pagos siguen siendo deterministas. La IA no debe completar tramos UNKNOWN ni convertir inferencias en registros de trabajo.

## Prioridad de la siguiente iteración

1. Aislar la identidad móvil, revocar sesiones y separar cuentas de demo.
2. Aislar errores de ingesta y validar la continuidad en un teléfono físico.
3. Corregir el recuento de visitas y proteger los movimientos de stock frente a reintentos.
4. Reducir las consultas de jornadas y medir el coste de reconstrucción antes de ampliar el piloto.
5. Entregar cierre semanal y exportación de horas. Probar el resumen de incidentes con datos ya disponibles.
