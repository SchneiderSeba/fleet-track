# Frontend de FleetTrack

La aplicación React y TypeScript ofrece el panel web de flota y la interfaz móvil **Driver GPS**. Vite compila la aplicación y Nginx sirve los archivos estáticos y reenvía `/api` y `/ws` al backend.

| Archivo | Responsabilidad |
| --- | --- |
| [main.tsx](src/main.tsx) | Inicio de sesión, navegación, mapa, historial, analítica y controles de simulación |
| [Phone.tsx](src/Phone.tsx) | Captura de ubicación, estado de GPS y conectividad, y controles de jornada |
| [phoneOutbox.ts](src/phoneOutbox.ts) | Cola y jornada persistentes por cuenta en IndexedDB; migración de la cola anterior |
| [phoneSync.ts](src/phoneSync.ts) | Reintentos y confirmaciones de posiciones, eventos GPS y cierres |
| [driver-sw.js](public/driver-sw.js) | Caché de la página pública Driver GPS y sus recursos estáticos para recargar sin conexión |
| [Administration.tsx](src/Administration.tsx) | Formularios y listados de administración |
| [api.ts](src/api.ts) | Solicitudes JSON, envío del JWT y manejo de errores HTTP |
| [Theme.tsx](src/Theme.tsx) | Selector global, persistencia del tema y paletas de los mapas |
| [style.css](src/style.css) | Colores semánticos y diseño responsive para todos los módulos |
| [nginx.conf.template](nginx.conf.template) | Proxy al backend, rutas de la aplicación y encabezados HTTP |

```mermaid
flowchart TD
    A["Inicio de sesión"] --> B{"Rol"}
    B -->|"DRIVER"| C["Driver GPS"]
    C --> D["Geolocalización y cola local"]
    D --> E["API móvil"]
    E -->|"Posición confirmada"| D
    B -->|"ADMIN"| F["Panel de flota"]
    F -->|"Seleccionar dispositivo"| G["Historial REST"]
    G --> H["Mapa con recorrido"]
```

- **Driver GPS** separa la conectividad del estado GPS. Un corte de Internet no implica un corte GPS: si llegan coordenadas se guardan en la cola. Ante un error de GPS se registra la pérdida sin fabricar posiciones. La UI muestra las lecturas confirmadas, las pendientes y los cierres de jornada en espera.
- **Overview** muestra la última lectura y dibuja el recorrido al seleccionar un dispositivo. **Trip history** permite elegir fechas. Los puntos reales y recuperados se distinguen de las estimaciones y de los intervalos sin cobertura.
- El WebSocket avisa al panel cuándo recargar la flota. El panel consulta por intervalos si el WebSocket se desconecta. Las imágenes del mapa provienen de OpenStreetMap.
- **Administration** gestiona el inventario y los usuarios. El backend autoriza cada operación.

Para compilar la interfaz, ejecuta `npm ci` y `npm run build` en esta carpeta. Para probarla con el backend, usa la [ejecución local](../README.md#ejecución-local).

## Centro de control y modos de color

**Live fleet** prioriza el mapa. Los indicadores cuentan vehículos online, offline y con pérdida de GPS; el selector lateral filtra la flota y muestra la última lectura de la unidad elegida. En el mapa, las líneas de medición, recuperación y estimación conservan etiquetas y estilos distintos en ambos temas. Un tramo desconocido no se dibuja como medido.

El selector **Light mode / Dark mode** está en la cabecera del panel, el inicio de sesión y **Driver GPS**. El modo oscuro es el predeterminado; la preferencia se guarda en el navegador y se comparte entre pestañas del mismo sitio. El tema afecta también los mapas de viajes, gráficas de reconstrucción, formularios de administración y simulación, tablas de costes, jornadas y fichas del conductor. No cambia permisos ni lógica de sincronización.

En **Driver GPS**, la conexión y el estado GPS van en tarjetas separadas. Los contadores muestran las lecturas confirmadas y las que siguen en el teléfono; **Stop sharing** destaca durante la captura, pero conserva el flujo existente.

Prueba la preferencia y el contraste de los controles principales con `npm run test:theme`. Para revisar la interfaz completa, alterna ambos temas en **Live fleet**, **Trip history**, **Reconstruction**, **Simulation**, **Administration**, **Trips**, **Work hours** y **Driver GPS**, y comprueba la selección tras recargar.

## Diseño compacto de la rama ui

La variante toma de la referencia visual la navegación lateral con cabecera baja, las tarjetas de indicadores unidas por divisores, las filas compactas, los formularios seccionados y las tramas del gráfico. La referencia usa variables de color sin definiciones adjuntas; FleetTrack emplea su propia paleta de grafito y acentos violeta en claro y oscuro, sin importar código de Supabase, dependencias de interfaz ni datos del proyecto de referencia.

- **Live fleet** muestra cuatro indicadores: total, online, offline y alertas GPS. Los filtros siguen aplicándose al listado y al mapa, no a los totales. No se pierde el mapa ni el acceso al historial. El encuadre automático cambia de inmediato para no dejar animaciones pendientes si se cambia de sección durante el ajuste.
- En pantallas de hasta 768 px, **Open navigation** abre un menú lateral. **Escape**, seleccionar una sección o pulsar **Close navigation** lo cierra y devuelve el foco al botón; al ampliar a escritorio vuelve la barra lateral fija. El tema también se puede cambiar desde la cabecera móvil.
- **Reconstruction** conserva la misma ventana de intentos recientes. Las barras tienen tramas por estado y los conteos figuran también como texto.
- **Trips → Cancel trip** abre una confirmación modal, con foco inicial en **Keep trip**. Cerrar el diálogo no cancela el viaje; **Confirm cancellation** conserva el control de versión y la auditoría existentes.
- **Driver GPS** y el inicio de sesión comparten el nuevo estilo; los botones de captura mantienen su tamaño táctil. El modo elegido se conserva en el navegador. No cambian los servicios, las rutas de API, los permisos ni la cola GPS.

Para probar la interfaz con datos demo, seguí la [previsualización local](../README.md#previsualizar-el-diseño-de-la-rama-ui).

## Horas de trabajo

WorkHours.tsx muestra jornadas, interrupciones y correcciones. Administración accede desde Work hours; el conductor desde My work hours. Driver GPS abre una nueva jornada con conexión y conserva su identificador y hora de cierre en IndexedDB. Un cierre offline se reenvía con su hora original hasta confirmación. Recargar, cerrar la página o cerrar sesión detiene la captura sin cerrar la jornada; se puede reanudar manualmente, o finalizar una jornada local conocida, desde la misma cuenta en el mismo navegador.

La pantalla de jornadas separa el acceso a la API (`workHoursApi`), la carga e invalidación (`useWorkHours`), la fila y el formulario. La página reciente y los detalles abiertos de un turno activo se actualizan como antes; las correcciones, revisión y registros de pago usan las mismas rutas.

## Recuperar datos después de un corte

1. Abre `/driver` con conexión hasta que indique que se puede reabrir sin Internet. El service worker de la compilación de producción guarda solo la página pública y sus archivos estáticos. No guarda respuestas de API, claves ni credenciales.
2. Inicia sesión y comparte GPS en primer plano. Si la red se corta, las lecturas válidas se almacenan antes de enviarse. Solo se retiran tras recibir `committed: true`. El contador de confirmaciones y la cola sobreviven a la recarga y a un nuevo inicio de sesión.
3. Tras recargar, usa **Resume sharing GPS** para volver a capturar o **End shift** para guardar el cierre; sin conexión solo se permite reanudar o cerrar una jornada ya conocida. Cuando vuelve Internet se reintenta automáticamente. Se migran las lecturas y el cierre de la versión anterior; las entradas inválidas se señalan y se conservan aparte de las que pueden continuar.
4. Si la sesión ya no existe o expiró, vuelve a iniciar sesión online con la misma cuenta. No borres los datos del sitio mientras queden lecturas o un cierre pendiente. El navegador no captura GPS con la página cerrada y puede pausar la captura en segundo plano.

Pruebas automatizadas de cola, reintento y caché del shell: `npm run test:phone`. La prueba en un teléfono físico sigue siendo necesaria.

## Tablero de despacho

En **Trips → Dispatch board**, filtra por fecha prevista en la zona del navegador, conductor y estado. Selecciona un viaje **Scheduled** y elige **Edit, reschedule or reassign** o **Cancel trip**. La cancelación requiere confirmación. Si el servidor detecta un solapamiento, indica el recurso en conflicto; si otro administrador cambió el viaje, descarta el formulario y abre el plan de nuevo antes de reintentar.

El seguimiento de GPS y el historial de ruta se conservan para viajes activos y finalizados, cuyo plan de despacho es de solo lectura. **Dispatch history** muestra el actor y los cambios. **Driver GPS → My trips** muestra el nuevo plan al actualizarse la lista; un viaje cancelado queda visible sin acciones de salida o llegada.

### Listado de viajes e historial cerrado

El tablero aplica fecha planificada, conductor y estado en el servidor. La fecha respeta el día local; el historial usa páginas de 25 y los viajes activos que coinciden con los filtros quedan por encima de la página. Al cambiar de página, el panel conserva el viaje seleccionado y consulta solo la última posición de ese viaje. La vista del conductor también pagina las asignaciones no activas y mantiene visible su viaje activo.

Un historial activo sigue actualizándose. Cuando el viaje termina, los avisos de cambios del dispositivo y la reconexión consultan primero una revisión pequeña; el mapa completo se descarga solo si cambió el historial. En móvil y cuando se pierde un aviso hay una comprobación ligera cada 30 segundos, no una descarga periódica de la ruta.

## Reproducción de rutas

En **Trip history**, o en **Route history** de una asignación en el panel o en Driver GPS, los controles de reproducción y el teclado recorren el mapa. **Previous/Next event** y las flechas del control de tiempo saltan a mediciones, bordes y centros de huecos. La ficha bajo el control explica la evidencia en ese instante. No se mueve ningún marcador durante un hueco desconocido ni entre mediciones continuas sin lectura en el instante seleccionado.

La interpolación sobre una trayectoria aceptada se distingue visualmente como estimación. Una lectura tardía aparece como GPS recuperado en la siguiente actualización. **Replaced estimates** superpone una ruta antigua con trazo de puntos sin convertirla en la ruta vigente. Los rangos amplios conservan los límites de lecturas indicados por el historial.

## Teléfono y vehículo asignado

- **Administration → Devices** muestra el mismo nombre **Driver phone XXXX** que **Driver GPS**, el vehículo por nombre y el identificador completo bajo **Device ID**. Los vínculos automáticos se administran desde la asignación del conductor en **Vehicles**. Un teléfono asociado no duplica el vehículo en **Live fleet**; sus lecturas previas se pueden consultar en **Trip history** como **standalone history**.
- **Driver GPS** indica el vehículo asignado al entrar y muestra **Linked vehicle** cuando el teléfono queda vinculado. La primera vez, iniciá **Start sharing GPS** en el celular que se usará. Solo se puede vincular de forma automática si hay un único vehículo asignado y no tiene otro dispositivo GPS. Abrir la sesión no inicia captura ni lo pone online por sí solo.
- Al volver a entrar en el mismo navegador y con la misma cuenta se conserva el vínculo. Cambiar de navegador, borrar sus datos o usar otro teléfono no transfiere automáticamente la asignación. La cola de GPS se conserva por navegador y cuenta, y un cambio de fuente se marca como intervalo desconocido en el reproductor en vez de unir puntos de dos dispositivos.

Live fleet y Trip history dibujan las muestras simuladas consecutivas usando los vértices de calle, sin simplificar las esquinas. Los registros anteriores sin geometría se ven como puntos o estimaciones etiquetadas, nunca conectados por atajos. El replay distingue el GPS registrado, el avance simulado y la geometría estimada; si no hay una posición fiable conserva un marcador gris en la última posición registrada, con su hora.

En **Simulation → Simulated vehicles and routes** se puede eliminar un vehículo o todos los generados por el simulador. Se requiere confirmación explícita. Los registros protegidos se mantienen y explican por qué; el estado pendiente indica que falta confirmar la limpieza de los datos del simulador y Traccar. **Start** queda inhabilitado hasta que termine.

### Paradas de un viaje

En **Trips**, selecciona un viaje programado y abre **Edit located stops**. Agrega paradas con nombre, latitud y longitud y reordénalas con **Move up** o **Move down**. El itinerario de texto libre queda como **Stop notes**. En **My trips**, el conductor puede usar **Confirm visit** aunque no tenga un GPS válido, o **Skip stop** e indicar el motivo. **GPS nearby · Not confirmed** no cuenta como visita. **Mark arrival** queda deshabilitado hasta que se cargan y resuelven todas las paradas localizadas; el conductor puede reintentar la consulta si falla. En viajes históricos cerrados con pendientes, el administrador puede explicar la omisión mediante **Explain historical omission**: se muestra el motivo, fecha y actor separado de la evidencia original sin confirmar una visita ficticia. **Route-based ETA to destination** sólo aparece mientras la evidencia vigente permite estimar la llegada al destino; al vencer sigue visible **Schedule-based estimate**, incluso si el cliente no consigue actualizar la consulta.

### Tarjetas de Administración

Fleets, Vehicles, Devices y Users se muestran en una grilla adaptable. Cada tarjeta
mantiene las acciones correspondientes y ofrece una foto opcional; usá **Add photo**
o **Change photo** para cargar un JPEG/PNG de hasta 2 MiB, reemplazarlo o quitarlo.
La foto se puede añadir después de crear el registro; cambiarla no modifica sus
asignaciones, incluido el enlace automático de Driver GPS.

### Centro de alertas operativas

En **Alerts**, un administrador ve los últimos incidentes de desconexión,
pérdida de GPS y desvío sostenido. Cada tarjeta indica vehículo, dispositivo,
apertura, duración, última lectura válida y si el incidente se recuperó o se
dejó de monitorizar. **Acknowledge** registra quién lo revisó sin cerrarlo.
**Open vehicle** lleva al vehículo en **Live fleet** cuando sigue disponible;
**Open trip** abre el viaje asociado. **Configure thresholds** ajusta los
segundos de espera y el ancho del corredor para la organización. Las tarjetas
se actualizan cada cinco segundos y no envían notificaciones externas.

## Inventario, equipos y compras

En Stock, la unidad de medida se introduce solamente al crear un artículo. Al editar es de solo lectura y se conserva en el formulario; si se necesita otra unidad, se crea otro artículo para mantener coherentes el saldo, los movimientos y los pedidos previos.

El panel **Inventory** del administrador tiene tres pestañas: **Stock** para catálogo, ubicaciones, movimientos y coste de consumo de vehículos; **Equipment** para registrar y asignar series; y **Purchasing** para proveedores, pedidos y recepciones parciales. Tras un error de red, reintentar una misma recepción en la misma pestaña conserva su identificador. En Purchasing se muestran inicialmente los pedidos pendientes, con filtros aplicados en servidor por estado, proveedor, fechas previstas y texto (artículo, SKU, proveedor, destino o número exacto #). La lista navega de 25 en 25; los contadores reflejan todos los resultados filtrados y un error ofrece reintento sin fingir cero. Una entrega incierta conserva su identificador y cantidad por organización/cuenta, con reintento independiente de los filtros incluso si el pedido ya está recibido. Tras confirmación se actualiza la lista y puede abrirse el pedido exacto; si se vacía una página, retrocede a una página disponible.

En **Stock** cada movimiento obtiene su propio UUID antes de enviarse; si falta confirmación, se conserva su contenido exacto por organización y cuenta durante la sesión de la pestaña (memoria como alternativa), incluso al cambiar de sección o recargar si el navegador permite almacenamiento. Se muestra **Retry movement confirmation** y no se admite otro movimiento desde ese formulario hasta resolver el anterior. Un 204 confirma el movimiento; fallos de red, autorización o servidor no se interpretan como éxito. La ruta nueva exige el UUID: un backend antiguo o un 404 genérico no elimina el borrador ni permite una escritura sin esa protección. No hay escritura automática sin conexión.

En **Equipment**, el administrador puede registrar la devolución física de una asignación abierta, aunque el conductor esté desactivado o no haya confirmado recepción. Exige condición y motivo y muestra la recuperación administrativa por separado del recibo original.

**My equipment**, en `/driver`, solo muestra las asignaciones del conductor autenticado. Puede confirmar recepción y devolución, indicar estado y adjuntar una foto opcional; requiere conexión. **Alerts → Inventory alerts** comparte el filtro abierto/cerrado con los incidentes operativos.

### Identidad estable de Driver GPS

Tras actualizar, reabrí `/driver` con Internet y volvé a iniciar sesión si la sesión es anterior al cambio. La cola nueva se conserva por organización y cuenta, también cuando se modifica el correo, y solo elimina lecturas confirmadas por el servidor. Un correo reutilizado no abre la cola de la cuenta anterior.
Las colas antiguas con clave de correo quedan intactas en IndexedDB o en el almacenamiento anterior y no se muestran ni se reenvían con la cuenta nueva: no guardaban prueba del titular de cada lectura. No borres datos del navegador si necesitás revisarlas. Antes de actualizar un entorno con datos reales, sincronizá las colas antiguas que aún tengan un titular conocido y verificá la confirmación. Si una inscripción se revoca, la vista pausa la captura cuando se entera, conserva la cola y sigue permitiendo cerrar una jornada existente.

### Sesión terminada o revocada

En **Administration → Users**, **Revoke sessions** pide confirmación y cierra las
sesiones de esa cuenta en todos sus dispositivos. No cambia la contraseña ni el
GPS asignado. El panel vuelve al inicio de sesión cuando el canal en vivo o HTTP
rechazan la sesión. En **Driver GPS**, **Sign in again** conserva la cola local;
entrar con la misma cuenta permite sincronizar las lecturas pendientes. Después
de entrar, retomá manualmente **Start sharing** para capturar lecturas nuevas.
Otra cuenta en el mismo teléfono no puede abrir esa cola.

### Ediciones concurrentes de cuentas

En **Administration → Users**, el formulario conserva la revisión de la
cuenta al abrir **Edit**, aunque la lista se actualice mientras se escribe.
Si otro administrador guarda o revoca sesiones antes, el servidor devuelve
409: se descarta el formulario (también cualquier contraseña introducida),
se actualiza el listado y se debe abrir de nuevo la ficha y revisar sus
valores actuales antes de guardar. No hay reintento automático de la edición
rechazada. Si no se puede actualizar, **Retry users** recupera la lista; no se
puede editar desde esos datos obsoletos. La creación de usuarios no requiere
revisión previa. Los clientes que todavía no reciben la revisión del backend
no habilitan **Edit** ni **Delete** para cuentas existentes.

**Delete** actualiza primero el listado y exige revisar la ficha actual si la
revisión cambió desde que se hizo clic. La confirmación incluye correo, rol y
estado; se envía la revisión exacta confirmada. Si otro administrador modifica
la cuenta antes del DELETE, el servidor devuelve 409 y sólo se actualiza el
listado: no se reintenta automáticamente. Se requiere una nueva confirmación.
Si no se puede actualizar, no es posible borrar desde la ficha obsoleta.

Prueba de dos sesiones de navegador con API sintética:
`CHROMIUM_PATH=/path/to/chromium npm run test:account-revision`.

### Qué cuenta usar

Las cuentas de ejemplo solo funcionan en la demo explícita. Para administrar
producción, usá un administrador nominal; para **Driver GPS**, la cuenta propia
del conductor. Si todavía no hay un administrador válido, seguí la
[guía de alta inicial](../docs/DEPLOYMENT_SECURITY.md).

### Visitas planificadas y detenciones GPS

En Trip efficiency y Trip progress, **Planned visits** muestra cuántas visitas se confirmaron del total, cuántas se omitieron y cuántas siguen pendientes. **GPS stops** es un indicador independiente y no confirma visitas. Si el viaje no tiene visitas estructuradas, se indica que no hay detalle en vez de mostrar 0 de 0. Al guardar el plan o registrar un resultado, el panel actualiza el historial sin esperar al próximo refresco.

### Revisión de jornadas y movimiento GPS

En **Work hours**, el administrador puede corregir horas, marcar una jornada cerrada como revisada y registrar un pago efectuado fuera de FleetTrack. El conductor ve sus horas declaradas y los estados de revisión y pago; también se muestran alertas de permiso GPS denegado, cierre tardío y duración atípica. La alerta de permiso se conserva en el móvil si no hay Internet y se envía al recuperar conexión o sincronizar el cierre. Los costes de **Trip efficiency** muestran el tiempo imputado al viaje, no el total remunerable.

En **Route history**, el tiempo en movimiento, detenido, en transición o sin velocidad medida se distingue del tiempo sin ruta GPS. Una velocidad ausente no marca al vehículo como detenido.

**Navegación en Work hours.** Se muestran 25 jornadas por página. El resumen más reciente se actualiza cada 15 segundos; las páginas anteriores no se sondean periódicamente. Abre **Signal interruptions and corrections** para consultar esos detalles. Solo se refrescan automáticamente mientras están abiertos y la jornada continúa activa.

### Actualizaciones del panel

La flota y la analítica se actualizan por cambios del WebSocket y al
reconectar. Analítica solo se pide en Flota en vivo y Reconstrucción;
fuera de las pantallas que usan vehículos tampoco se descarga su lista.
La flota pasa a demorada (12 s) o desconectada (30 s) según la última señal,
sin descargar de nuevo todas las unidades. Si el canal en vivo no está
disponible, las vistas activas conservan el sondeo de respaldo.

### Estructura de la interfaz web

`src/main.tsx` monta React, el tema y la caché. `App.tsx` conserva la sesión
y decide si mostrar la web de administración o la vista de conductor;
`Login.tsx` presenta el formulario. En `src/workspace/`, `ControlRoom.tsx`
coordina la navegación y la selección. Flota en vivo, mapa, historial de
vehículo, reconstrucción y simulación tienen componentes propios. La
conexión WebSocket y las consultas del panel viven en hooks separados.
La estructura no cambia rutas, diseño ni permisos.

**Alertas operativas y de inventario.** El filtro compartido consulta el servidor, con navegación independiente de 25 incidentes por lista (primera, anterior y siguiente). Cambiar de filtro reinicia ambas listas. Las alertas se ordenan por fecha de apertura descendente, incluso al ver todos los estados. El total de abiertas no depende de la página filtrada. Las consultas se actualizan cada cinco segundos solo con la vista montada y el navegador enfocado; un fallo marca el último total confirmado como desactualizado o indica que no está disponible, con botón de reintento. Los controles de reconocimiento y umbrales permanecen.

**Inventory → Movement history.** La selección Location se envía al servidor antes de paginar. Se consultan 25 movimientos usando un cursor por ID, con First/Previous/Next; cambiar ubicación o cuenta vuelve a la primera página. Los fallos de lectura muestran un estado explícito y Retry, no un historial vacío. Guardar un movimiento actualiza las consultas del stock y las páginas de historial.

### Ficha del vehículo

En Administration → Vehicles → Edit, los campos de identificación y asignación
se editan dentro de la propia tarjeta, con Save/Cancel. Los selectores de flota
y conductor deben estar confirmados antes de enviar cambios. Si un conductor
se deshabilita con el formulario abierto, el servidor rechaza la nueva asignación,
se refresca el selector y se conserva la selección inválida hasta elegir un
conductor activo o **Unassigned** (sin perder nombre ni demás datos). El
conductor ya asignado puede conservarse aunque se haya deshabilitado, o retirarse
explícitamente. Vehicle profile
abre una vista exclusiva con URL de vehículo (navegación Atrás y recarga conservan la selección), con foto, ficha técnica y edición del consumo L/h,
comparativas de km observados (Day/Week/Month, Europe/Dublin), odómetro manual,
historial paginado de repuestos instalados y mantenimiento preventivo con
intervalos de fecha/km, vencimientos y registro de servicio. Permits and
documents sigue accesible en la ficha. Las estimaciones de ruta y los huecos no
se presentan como km medidos; la ausencia de cobertura no se muestra como
cero, y la tasa L/h no se convierte en litros reales sin horas de motor.
Las operaciones de historial conservan en la pestaña su identificador y
contenido exactos para confirmar una respuesta perdida, separadas por cuenta,
organización y vehículo. No se genera movimiento de stock por registrar una
instalación. Hay estados de carga, error y reintento; mantener la paleta
clara/oscura y navegación responsive.

### Administrative trip interruption
In Trips → Trip tracking, use Interrupt active trip, review the safety/custody reminder,
enter a reason and confirm. Interrupted trips retain their history and pending stops,
including a distinct status/filter and the recorded interruption time/reason.

The Trips dispatch board includes Licence and vehicle document policy. Select independent
off/warn/block modes for dated expirations and unknown/missing records, then Save policy.
Assign/edit reviews warnings and requires acknowledgement; blocking violations prevent
assignment with the affected document titles and dates.


## MyAdmin Cloud
El proxy permite exclusivamente `GET /internal/telemetry`, sin query, a la
lectura opt-in de agregados del backend. Aplica límites de frecuencia/conexión
y no reenvía cuerpo, cookies, clave de dispositivo u otras cabeceras del cliente
(aparte del Bearer de monitoreo). El resto de `/internal/` continúa devolviendo
404, sin dominio adicional para backend ni servicios privados. No hay
modificación de la UI, ni secretos en frontend. Ver [configuración backend](../backend/README.md).
