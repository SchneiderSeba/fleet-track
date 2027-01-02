# Estado de FleetTrack

Última actualización · 16 de diciembre de 2026

Estado · Implementación inicial y pruebas de integración

## CI de flota en vivo · 20 de diciembre de 2026

- El job `fleet-live` separa la comprobación de paneles inactivos del reinicio y la ingesta de las pruebas GPS. Usa su propia pila descartable y una segunda organización sin telemetría previa. Distingue fallos de arranque, semilla y WebSocket; conserva la comprobación estricta de silencio y agrupamiento. Ver [pruebas](tests/README.md). No cambia servicios ni datos de producción.

## Aislamiento de WebSocket · 1 de enero de 2027

- El lector de revisiones ya no realiza escrituras ni cierres de sockets. Los buzones de sesión fusionan invalidaciones pendientes, conservan el orden del marcador de resincronización y tienen capacidad acotada; Tomcat limita las escrituras y el cierre. Los clientes sanos no esperan al cliente lento.
- Verificado localmente en Java 21: siete pruebas de concurrencia, admisión, revocación y timeout sintéticos, y una de WebSocket real sobre Tomcat 10.1.49 con autenticación y revisiones sintéticas. La saturación TCP real no se indujo; no hay migración, despliegue ni cambios en producción.

## Admisión WebSocket independiente · 2 de enero de 2027

- 250 plazas autenticadas separadas de 32 pendientes; límites por par TCP, de frecuencia de handshake y de verificaciones simultáneas. El plazo de autenticación de 4 s no depende del lector de revisiones. Se conserva el aislamiento por organización, los buzones y los timeouts de transporte.
- 13/13 pruebas locales Java 21 aprobadas, incluidas dos conexiones HTTP WebSocket reales contra Tomcat (cuota por par, 429 pese a cabeceras reenviadas, promoción, aislamiento y recuperación). Saturación y autenticación lenta se simularon sin carga real de red ni datos de producción.

## Reintentos de movimientos de inventario · 23 de diciembre de 2026

- V31 y Stock: una operación UUID conserva una sola confirmación transaccional por organización y cuenta, incluidas las transferencias de dos apuntes. Al perder la respuesta, el formulario conserva la solicitud exacta en la misma pestaña para reintentar sin duplicar.
- Verificado: compilación y pruebas de Maven, TypeScript/Vite y regresión de persistencia del borrador; API HTTP real sobre PostgreSQL 17/PostGIS y Redis descartables, incluyendo saldo, concurrencia, aislamiento, rechazo de contenido diferente, reversión y compatibilidad. Sin producción.

## Unidad de inventario inmutable · 24 de diciembre de 2026

- V33 y Stock impiden cambiar la unidad tras crear un artículo sin cambiar históricos. Regresiones HTTP incluidas para stock cero y positivo, un pedido y permisos. Sin intervención en producción.

## Recuperación administrativa de equipos · 25 de diciembre de 2026

- V35 registra condición, motivo y administrador de la devolución física sin inventar una recepción del conductor. La recuperación de equipos de cuentas desactivadas conserva históricos y no reactiva cuentas. Las pruebas HTTP descartables cubren reintentos concurrentes, aislamiento y cuarentena de equipos dañados.

## Cierre de viajes y omisiones históricas · 25 de diciembre de 2026

- V36 impide cerrar un viaje con paradas localizadas pendientes mediante el bloqueo transaccional compartido del viaje. Las omisiones administrativas históricas se registran por separado sin reescribir evidencia ni resultados. CI incluye regresiones HTTP de concurrencia, reintentos, historial y organización.

## ETA con distancias geográficas · 30 de diciembre de 2026

- El ETA de paradas usa geometría geográfica WGS84 y distancias esferoidales, no unidades de Web Mercator. Regresiones HTTP sintéticas en dos latitudes incluyen corredor, avance y velocidad; ejecución en CI descartable. Sin producción.

## Completado

- Revisión MVP, sección 3, opción 1: Work hours carga 25 jornadas por página y consulta los detalles al abrirlos. Verificado en PostgreSQL 17/PostGIS con 205 jornadas, paginación con fechas idénticas y permisos entre organizaciones. Pruebas JVM verifican una consulta de negocio por página y tres en la API de compatibilidad para 200 jornadas. Compilación de frontend y backend aprobada. Sin desplegar.

- Revisión MVP, sección 2, opciones 4 y 5: V24 separa jornadas declaradas, revisadas y con pago registrado, sin ejecutar nómina ni pagos; V25 distingue la velocidad ausente y aplica una clasificación compartida en historial y eficiencia. Verificado en PostgreSQL 17/PostGIS y Redis con datos sintéticos, incluyendo revisión y pago idempotentes, aislamiento entre organizaciones, pérdida de permiso durante un cierre offline y un recorrido con arranque, parada, transición, velocidad ausente y hueco GPS. Compilaciones y pruebas del frontend y backend aprobadas. Integrado en `main` como `8afb6ae`; Railway aplicó V24 y V25.

- Identidad GPS (punto 1 de la revisión): V20 separa las colas por cuenta y organización, mantiene los dispositivos verificables y permite revocar sin borrar historial. La cola antigua se conserva en cuarentena local. Probado localmente con PostgreSQL 17/PostGIS, Redis y un doble del transporte Traccar. Pendiente el piloto físico y el despliegue de esta rama.

- Puntos 17–19 implementados en la rama `feat/inventory-equipment-purchasing`: inventario por depósito/vehículo, equipos serializados, proveedores, entregas parciales, alertas y coste de consumo. Las V17–V19 se aplicaron en PostgreSQL 17/PostGIS y las pruebas HTTP cubrieron saldos, concurrencia, aislamiento, evidencia privada y recepción idempotente. Producción sin cambios.

- Usuarios unificados con exactamente ADMIN y DRIVER (V6). Se verificaron cuentas antiguas, bloqueo de OPERATOR migrado, asignaciones y aislamiento entre organizaciones. Se conserva el directorio antiguo como referencia. Las sesiones requieren nuevo inicio de sesión por el identificador de usuario en JWT.
- Punto 3 implementado con V7: jornadas desde Start sharing GPS hasta Stop sharing, interrupciones sin cierre automático, consulta del conductor y correcciones auditadas del administrador. Pruebas de API para inicio concurrente, cierre repetido, aislamiento y auditoría; compilación de frontend y backend en Docker. Inicio online y sincronización pendiente del cierre documentados; pendiente validación física en un móvil y despliegue de esta revisión.


- Se preservó la especificación original en [PROJECT_CONTEXT.md](PROJECT_CONTEXT.md).
- Se prepararon el [plan por fases](ROADMAP.md), la [arquitectura propuesta](ARCHITECTURE.md) y los [ADR iniciales](docs/adr/README.md).
- Se documentaron los módulos con diagramas de flujo y enlaces al código. Se verificaron los enlaces locales y la cobertura del [índice de guías](README.md#guías-por-módulo).
- Se añadió el [listado de prioridades](TODO.md) y se implementaron la asignación y el seguimiento de viajes. Docker Compose aplicó la migración V4 y la prueba de integración verificó creación, visibilidad por conductor, aislamiento entre organizaciones, salida, ubicación persistida, llegada y reintentos. La estimación usa el horario planificado y el retraso de salida.
- Se aplicó un estilo común al panel, las secciones de administración y la vista del conductor. La navegación del panel se verificó en Brave y se comprobó el ancho de 390 px en Viajes y Driver GPS.
- Se implementó en local el punto 2 del [TODO](TODO.md). La migración V5 añade el perfil vial y la línea planificada. Se verificaron permisos, desvíos, tiempos, paradas, huecos desconocidos y el filtro de vías. El servicio también reconstruyó tres tramos de prueba con el extracto de Dublín.
- Se revisaron las API, licencias y documentación de Traccar y LeuvenMapMatching.
- Se creó el repositorio privado `SchneiderSeba/fleet-track` y se separaron los siete servicios.
- Se añadió `/driver` para capturar ubicación, registrar el teléfono en Traccar y confirmar cada posición guardada. La prueba de integración verifica el recorrido con una posición de ejemplo.
- GitHub Actions verificó el registro de un teléfono de prueba, el envío por Traccar, la persistencia en PostgreSQL y la deduplicación. [Ejecución de CI](https://github.com/SchneiderSeba/fleet-track/actions/runs/49335449093)
- El extracto de Dublín cargó 6.769 nodos viales. LeuvenMapMatching reconstruyó tres recortes cortos de prueba. Sigue pendiente el informe de precisión del plan.
- Se aprovisionó el [proyecto de Railway](https://railway.com/project/8312375c-3b03-44f0-a44b-607ef632512b) con siete servicios y volúmenes separados. Se verificó en el navegador la pantalla HTTPS de [Driver GPS](https://frontend-production-6f9f1183.up.railway.app/driver).
- Se verificó en Railway la revisión `554336f` con los siete servicios activos. La prueba HTTPS registró un dispositivo, guardó una lectura ficticia en PostgreSQL mediante Traccar y comprobó que reenviarla mantenía una sola posición.

## Paginación de movimientos de inventario · 23 de diciembre de 2026

- V32 agrega un índice por organización, ubicación e ID. El nuevo listado aplica el filtro de ubicación en el servidor, con páginas de 25 movimientos; conserva la API anterior. La interfaz incluye navegación y recuperación de errores.
- Verificado localmente con Java 21, Spring Boot, PostgreSQL 17/PostGIS y Redis descartables: 58 movimientos antiguos de una ubicación ocultos bajo 120 más recientes, páginas sin solapamiento, inserción durante la navegación, permisos y snapshot anterior. Compilación de frontend y backend, pruebas de consulta/estado y navegación en Chromium con API sintética aprobadas. Se añadió CI dedicada; producción sin cambios.

## Paginación de compras · 24 de diciembre de 2026

- V34 agrega índices para las páginas y filtros de pedidos. El panel consulta 25 pedidos, contadores y filtros del servidor; conserva la confirmación de entrega pendiente aunque cambie la página o el estado del pedido. Sin cambios de pedidos históricos ni intervención en producción.
- Regresiones HTTP descartables con 215 pedidos pendientes, organización externa, filtros, inserción durante paginación y recepción idempotente del pedido más antiguo.

## Ficha del empleado y administración de flota (punto 4)

- Administración: ficha del conductor, licencias, permisos, vencimientos y documentos privados; matrícula, marca y modelo de vehículos, con asignación de flota, conductor y dispositivo.
- El conductor solo consulta su ficha, sus propias descargas y los vehículos que tiene asignados. De los permisos de vehículo solo ve los datos, no los archivos.
- Verificado con el frontend compilado, Spring Boot, PostgreSQL/PostGIS y Redis locales: migración V8, prueba de gestión de flota (CRUD, adjuntos, reasignación y aislamiento entre organizaciones) y regresión de jornadas. No se usaron datos reales ni se probó GPS físico.

## Eficiencia y costes (punto 5)

- Revisión MVP, sección 2 (visitas): el historial cuenta las visitas confirmadas, omitidas y pendientes desde `trip_stops` sin mezclarlas con las detenciones GPS. Prueba local con PostgreSQL 17/PostGIS y Redis: dos confirmadas de tres, una detención GPS, viaje con visita pendiente sin telemetría y viaje antiguo sin detalle; también se verificó el aislamiento entre organizaciones. Pruebas de renderizado y compilación del frontend aprobadas. Integrado en `main` como `bfa3c17` y verificado en Railway.
- V9 añade el plan de distancia y los importes de combustible, peajes y tarifa horaria estimados y registrados. El panel del conductor muestra avance temporal sin datos de costes.
- Se conservaron por separado la distancia medida y estimada. Los vacíos de GPS no inflan el recorrido, y el coste registrado por kilómetro no se muestra con cobertura parcial.
- Verificado localmente: compilación de frontend y backend, V9 sobre PostgreSQL/PostGIS, integración de eficiencia con datos sintéticos, aislamiento entre organizaciones y regresiones de fichas de empleo y jornadas. Esto no sustituye la validación con GPS físico.

## Recuperación fiable del GPS móvil (punto 6)

- Driver GPS guarda posiciones, transiciones de señal, estado de jornada y cierres en una cola de IndexedDB por cuenta. La carga inicial online prepara la reapertura offline de la página pública; las solicitudes y credenciales siguen fuera de la caché. Los eventos solo se retiran tras confirmación, y conectividad y GPS se muestran por separado.
- Verificado con pruebas automatizadas de restauración, privacidad de la caché, reintentos, deduplicación y aislamiento; frontend y backend compilados. Integración local de señales y horas con PostgreSQL/PostGIS y Redis, usando un doble de Traccar para el alta del dispositivo.
- Falta el escenario de cierre con un teléfono físico; no implica captura en segundo plano. Ver [prueba manual](tests/README.md#recuperación-móvil).

## Rediseño Centro de control

- Live fleet adopta un mapa central, indicadores compactos, marcadores de vehículos y un detalle de la unidad seleccionada. Driver GPS separa visualmente GPS y conexión.
- Los temas oscuro y claro se aplican a todas las secciones y al inicio de sesión. El tema se conserva en el navegador; no se modificaron las API, la base ni la protección de inicio de sesión.
- Se ejecutaron las pruebas de temas, contraste y recuperación móvil, además de la compilación del frontend. Ver [guía del frontend](frontend/README.md#centro-de-control-y-modos-de-color).

## Tablero de despacho (punto 7)

- Los administradores pueden editar, reprogramar, reasignar y cancelar viajes pendientes. Los cancelados conservan su plan y auditoría; no pueden iniciarse.
- V10 registra versiones, cancelaciones y cambios de despacho. El backend serializa los cambios del calendario por organización y rechaza reservas concurrentes de vehículo o conductor. El criterio de cierre usa dos sesiones independientes de administrador.
- Validación local: compilaciones de Java y React, V10 con PostgreSQL/PostGIS, prueba de concurrencia de despacho y regresiones de costes, jornadas, recuperación móvil y temas. Se usaron datos sintéticos y un doble para el alta del dispositivo GPS.
- El [diagrama del README](README.md#infraestructura-actual) distingue el acceso público, la red privada, la persistencia y el flujo GPS de los siete servicios activos en Railway.

## Reproductor y calidad de reconstrucción (punto 10)

- Los historiales de vehículo y de viajes asignados tienen reproducción temporal, mapa, causas de los huecos y una capa separada para estimaciones reemplazadas. Las lecturas que llegan tarde tienen prioridad sobre la estimación anterior.
- El motor puede abstenerse cuando encuentra otra vía comparable entre las mismas anclas. El índice V11 cubre intentos activos e históricos sin reescribir los resultados anteriores.
- Validado en Chromium y contra Spring Boot, PostgreSQL/PostGIS y Redis: reproducción, razón de abstención, recepción tardía, consulta de la estimación anterior, vista de conductor y aislamiento. También pasaron la regresión de costes y las pruebas de perfiles viales.
- La evaluación reproducible compara rutas sintéticas con verdad de referencia separada. En 12 recortes generados a partir del extracto de Dublín: 11 estimaciones, 2,03 m de error absoluto medio, 98,16% de coincidencia vial media y 8,33% de abstención. No mide precisión de campo.

## Pendiente

| Fase | Estado |
| --- | --- |
| 1. Base y pruebas de integración | Contenedores y migración inicial. Validación en curso |
| 2. Seguimiento en vivo | Ingesta, geolocalización móvil y mapa inicial. Validación en curso |
| 3. Resiliencia y detección de huecos | Cola persistente, confirmaciones, estados y detector inicial. Pendiente completar reconciliación histórica |
| 4. Reconstrucción de rutas | Grafo de Dublín y HMM inicial. Evaluación sintética disponible; pendientes mediciones de campo y validación de restricciones de giro |
| 5. Producto operable | Histórico, analítica básica, controles y CRUD inicial. Pendiente centro de alertas |
| 6. Validación y entrega | Pendientes matriz completa, rendimiento y prueba con un móvil físico |

## Validaciones y decisiones abiertas

| Validación o decisión | Resolver en |
| --- | --- |
| Versión de Traccar, formato OsmAnd, identidad estable, observaciones inválidas y recuperación por REST | Fase 1 |
| Compatibilidad de Python y dependencias, límites del grafo y artefacto OSM reproducible | Fase 1 |
| Plazos de conectividad, cierre de sincronización y política de reconciliación histórica | Fase 3 |
| Ponderaciones de la heurística y condiciones para devolver `UNKNOWN` | Fase 4 |
| Retención de datos y parámetros de operación fuera de la demo | Antes de usar datos reales |

La implementación usa el reenvío JSON de Traccar para la ingesta en vivo. PostgreSQL conserva la bandeja de entrada antes de notificar por Redis Streams. Los simuladores y los teléfonos reintentan hasta recibir confirmación de persistencia.

## Próximo hito

Verificar captura y permisos en un teléfono físico, incluidos el inicio y la detención de la lectura.

## Previsualización de la interfaz compacta (rama ui)

- Adaptación de la referencia Triage al frontend de FleetTrack: barra lateral y menú móvil, indicadores agrupados, listas y formularios compactos, tramas de resultados y confirmación de cancelación accesible. Se mantienen los temas claro y oscuro, el mapa, el reproductor y los flujos existentes; no hay cambios de API ni de infraestructura.
- Compilación TypeScript/Vite y 12 pruebas de tema, GPS offline y reproducción aprobadas. En Chromium con API simulada se verificaron escritorio y móvil (1440, 390 y 320 px), acceso de ambos roles, filtros, historial, tema persistente, navegación por teclado y cancelación con la versión esperada. No se conectó la vista previa a producción.
- Pendiente de revisión visual del usuario antes de fusionar. Consultá [cómo previsualizar la rama](README.md#previsualizar-el-diseño-de-la-rama-ui).

## Vínculo entre Driver GPS y vehículo

- Administración y Driver GPS muestran el mismo nombre abreviado para un teléfono. Un conductor puede enlazar automáticamente su teléfono al único vehículo asignado si no tiene otra fuente. Se conserva el vínculo al volver a entrar, se evita duplicar el vehículo en vivo y no se renombran ni trasladan puntos antiguos. V12 guarda los períodos de asociación; no se modifica Traccar ni se inicia captura al iniciar sesión.
- Comprobado con Maven, TypeScript/Vite, 13 pruebas de frontend, PostgreSQL/PostGIS y Redis locales. Integración de vínculo y regresiones de recuperación de GPS, fichas y reproductor con posiciones sintéticas, más Chromium móvil y escritorio contra la API local. No sustituye una prueba con GPS físico en producción.

### Corrección: recorridos simulados y marcador de replay

Las simulaciones nuevas conservan las esquinas del grafo vial en la telemetría. Live fleet y Trip history omiten los enlaces sin continuidad verificable; el histórico anterior se conserva. El marcador del replay sigue el trazado disponible y conserva la última posición registrada, etiquetada, en los huecos sin evidencia.
Verificado con 100 semillas viales de Dublín, pruebas de cola y del timeline, Chromium en ambos temas y APIs locales con PostgreSQL/PostGIS. La evaluación sintética del motor de reconstrucción no cambió.

### Limpieza de simulación individual o masiva

Agregada en Simulation. Las rutas sintéticas se pueden eliminar sin borrar viajes planificados, GPS real ni vehículos con dependencias. V13 conserva las solicitudes y bloquea reenvíos de generaciones anteriores. Verificado en PostgreSQL/PostGIS, con los tests del worker para SQLite y con Chromium para confirmación, protección y estado pendiente. No se aplicó ningún borrado a producción.

### Punto 9: paradas confirmadas y ETA

V14 añade paradas con ubicación y orden, confirmación por el conductor u omisión con motivo, y una sugerencia de proximidad que nunca resuelve una parada. Trips y My trips distinguen el ETA de ruta de la estimación de horario, con caducidad explícita. Verificado en PostgreSQL/PostGIS con GPS sintético, inicio planificado, límites de acceso entre organizaciones, cambios concurrentes mediante versión y caducidad. No mide precisión del ETA en campo.

### Tarjetas de Administración con fotos

Fleets, Vehicles, Devices y Users usan tarjetas adaptables y conservan sus acciones y vínculos. V15 añade fotos opcionales JPEG/PNG, normalizadas a JPEG sin metadatos y accesibles únicamente por ADMIN de la organización. Se verificaron carga, reemplazo y retiro en PostgreSQL, permisos y formatos, y la interacción de los cuatro apartados en Chromium.

### Punto 8: centro de alertas operativas

V16 agrega incidentes durables y umbrales por organización. **Alerts** permite
filtrar incidentes, reconocerlos y consultar su recuperación, última lectura,
duración y vehículo o viaje. GPS y conectividad se evalúan por separado; los
desvíos requieren muestras consecutivas en una ruta planificada. Una baja o pausa
de monitoreo no se presenta como recuperación.

Verificado con PostgreSQL/PostGIS y Spring Boot usando telemetría sintética,
incluidos duplicados, pérdida y recuperación, GPS desactualizado, acceso entre
organizaciones y configuración. TypeScript/Vite y recorridos de escritorio y
móvil en Chromium cubren la interacción. No se probaron dispositivos físicos.

### Seguridad del MVP: V21

La revocación de sesiones se verifica con Spring Boot, PostgreSQL y un WebSocket
real: HTTP devuelve 401 al token anterior y el canal en vivo lo cierra en la
siguiente validación. La prueba web conserva la cola del GPS tras reautenticar
con la misma cuenta. Queda por medir el intervalo sin posiciones nuevas en un
teléfono físico.

### Seguridad del MVP: V22

La demo requiere activación explícita. Producción no crea cuentas de ejemplo ni
acepta sus sesiones. El alta inicial de un administrador nominal es opcional y
de una sola vez; la migración preserva los usuarios existentes. Para desplegar
este cambio quedan la verificación de un administrador nominal en Railway y el
ensayo de restauración del piloto, descritos en la guía de despliegue seguro.

Verificación local: Java 21 y cuatro pruebas unitarias; arranque y reinicio
sobre PostgreSQL 17/PostGIS y Redis, rechazo de una sesión anterior de demo,
inicio de sesión del administrador nominal, y respaldo/restauración de una
base sintética separada. No se usaron cuentas, secretos ni datos del piloto.

### Seguridad del MVP: V23

Se aislaron las posiciones defectuosas y los reintentos de telemetría por
evento, con diagnóstico por organización. Verificado en Java 21,
PostgreSQL/PostGIS y Redis: cuarentena durable, progreso de dos flotas ante un
fallo, recuperación tras reiniciar, confirmaciones sin duplicados y sin falsos
acuses. No se usaron dispositivos ni datos de producción.

### Rendimiento del MVP: V27

La reconstrucción GPS procesa por dispositivo los intervalos afectados por
lecturas nuevas o tardías. La conciliación histórica tiene un cursor durable y
se ejecuta por lotes; los logs registran duración de ciclo y espera del trabajo
pendiente. Pasaron pruebas locales de duplicados, lecturas tardías, historial
de estimados, sincronización y conciliación sobre PostgreSQL/PostGIS y Spring.
No se midió la capacidad de producción.

### Ficha individual y mantenimiento de vehículos (V37)

Implementada edición en tarjeta y ficha individual de Administration con
consumo L/h configurable, características técnicas, comparativas de distancia
observada (día/semana/mes), odómetro confirmado, historial de repuestos y
planes/servicios preventivos por fecha y kilometraje. V37 agrega exclusivamente
tablas nuevas y conserva datos históricos. Las estadísticas excluyen geometría
estimada y intervalos sin evidencia; los planes no toman estimaciones GPS como
odómetro ni bloquean automáticamente un vehículo. Verificado con 15 pruebas Java (incluidas cuatro de calendario/DST y estados
de mantenimiento), migración completa y HTTP en PostgreSQL/PostGIS de CI, 36
pruebas frontend y Chromium con API sintética, incluida recarga y Atrás en la
URL propia del vehículo. Pendiente de revisión y despliegue autorizado; no se
probaron registros de producción ni odómetros físicos.

- Asignación de conductor activo (01/01/2027): el guardado de vehículo bloquea las
  nuevas asignaciones a cuentas deshabilitadas bajo el bloqueo transaccional de
  la organización. Mantiene la asignación existente para editar otros campos,
  con desasignación explícita y sin alterar historial. El selector conserva la
  elección obsoleta y pide corregirla tras refrescar la lista. Verificado en
  PostgreSQL 17.12 desechable y HTTP/Tomcat con JWT (cinco casos nuevos, incluido
  bloqueo concurrente), 25 pruebas Java en total, 25 pruebas frontend y dos
  escenarios Chromium con API sintética. Compilaciones aprobadas. Sin cambios
  de esquema ni producción.

- Administrative trip interruption (V38): explicit terminal state and audit reason,
  historical GPS retained, active assignment released; unresolved visits and equipment
  require separate recovery. Added disposable PostGIS HTTP regression.

- Organization-level dispatch compliance (V39): configurable expired/unknown policy,
  warning acknowledgement, server-side blocking on assignment and edits, independent
  tenant settings and disposable HTTP regression.


## Telemetría operativa agregada para MyAdmin Cloud · 31 de diciembre de 2026

- Lectura HTTPS opt-in de agregados acumulados y latencia reciente, con
  instancia/UUID y token máquina independiente, sin consultas ni trabajo nuevo.
- GPS recibido/descartado se contabiliza solo tras transacciones durables,
  deduplicadas y verificadas; no se exportan rutas reales, identidades o datos GPS.
- Nginx expone exclusivamente la ruta de lectura, conservando el resto de
  servicios internos protegidos. Sin cambios de migraciones ni producción.

- Validado localmente: 19 pruebas Java 21 con PostgreSQL 17.12 descartable (incluye deduplicación, rollback y cuarentena), una prueba adicional HTTP/Tomcat con cadena OAuth real, Nginx 1.26.3 con servidor sintético y muestra aceptada por el esquema de MyAdmin. No se ejecutó la pila completa de Docker Compose/PostGIS ni dispositivos físicos; no se modificó producción.

## Edición concurrente de cuentas · 1 de enero de 2027

- V40 agrega una revisión de edición independiente de la versión de sesión. El
  PUT de cuentas existentes compara la revisión bajo bloqueo de fila y devuelve
  409 si la ficha cambió; no reabre cuentas ni restaura roles o correos antiguos.
- El frontend conserva la revisión del formulario, descarta el intento en
  conflicto, actualiza usuarios y exige abrir y revisar la ficha actualizada.
- Validación local: 21 pruebas Java (incluida migración V1–V39 con cinco cuentas
  sintéticas y actualización V40 sin alterar sus sesiones/credenciales, HTTP
  con JWT, accesos cruzados, dos escrituras simultáneas 200/409), compilación
  TypeScript/Vite, dos contextos Chromium y 16 pruebas frontend de tema,
  eficiencia, horas y GPS. No se modificó producción, no se ejecutó el
  Compose completo; desplegar backend antes del frontend.

## Baja concurrente de cuentas · 2 de enero de 2027

- DELETE de usuarios requiere la revisión de la ficha vigente y bloquea la fila por organización. No borra ni audita al detectar un cambio. El navegador consulta la ficha antes de confirmar, muestra identidad, rol y estado y exige una nueva acción ante 409.
- Verificado con Java 21 y HTTP real contra PostgreSQL 17.12/PostGIS descartable: las 40 migraciones, dos administradores concurrentes (sólo una mutación gana), revisión ausente/obsoleta, permisos y baja propia. Compilación TypeScript/Vite, 36 pruebas unitarias frontend y 2 pruebas Chromium aprobadas. No se modificó producción ni se ejecutó Compose completo; desplegar backend antes del frontend.
