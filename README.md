# FleetTrack

FleetTrack es un proyecto de seguimiento de flotas. El MVP combinará un mapa en vivo, recuperación de posiciones tras cortes de Internet y estimación de trayectos cuando falten mediciones GPS. La demo utilizará vehículos simulados sobre la red vial de Dublín.

El monorepo contiene contenedores independientes para el frontend, el backend, el simulador, la reconstrucción, Traccar, PostgreSQL/PostGIS y Redis. Consulta [PROJECT_STATUS.md](PROJECT_STATUS.md) para el alcance verificado.

## Infraestructura actual

FleetTrack corre en un único proyecto de Railway con **7 servicios en producción** y una réplica por servicio. El único punto de entrada público es el frontend HTTPS; Nginx deriva la API y el WebSocket por la red privada. Docker Compose reproduce los mismos siete bloques para desarrollo local.

```mermaid
flowchart TB
    ADM["Administrador · panel de flota"]
    DRIVER["Conductor · Driver GPS e IndexedDB"]
    MAPS["OpenStreetMap · teselas del mapa"]
    GH["GitHub · rama main"]
    CI["GitHub Actions · pruebas automatizadas"]

    subgraph PROD["Railway · FleetTrack / production"]
        WEB["frontend · Nginx + React"]
        subgraph PRIVATE["Servicios privados"]
            API["backend · Spring Boot / Java 21"]
            SIM["simulator · Python + cola SQLite"]
            TRAC["traccar · OsmAnd + base H2 propia"]
            REDIS["redis · Streams + volumen"]
            DB[("postgres · PostgreSQL / PostGIS + volumen")]
            MATCH["reconstruction · FastAPI + LeuvenMapMatching · grafo vial"]
        end
        WEB -->|Proxy /api y /ws| API
        API -->|Usuarios, despacho y telemetría mediante SQL| DB
        API -->|Avisos de trabajo| REDIS
        REDIS -->|Consumo y reintentos| API
        API -->|Alta y posiciones del teléfono| TRAC
        TRAC -->|Reenvío JSON de posiciones| API
        API -->|Solicitud para reconstruir huecos| MATCH
        SIM -->|Posiciones simuladas OsmAnd| TRAC
        SIM -->|Estado, control y confirmaciones| API
        SIM -->|Rutas de demo| MATCH
    end

    ADM -->|HTTPS| WEB
    DRIVER -->|HTTPS /driver · GPS| WEB
    ADM -->|Teselas HTTPS| MAPS
    GH -->|Ejecuta pruebas| CI
    GH -.->|Fuente de los contenedores| PROD
```

**Flujo del GPS:** Traccar entrega las posiciones al backend y PostgreSQL conserva el registro definitivo. Redis ayuda a distribuir el trabajo, pero no sustituye esa persistencia. El navegador y el simulador pueden reenviar lecturas pendientes hasta recibir confirmación. El motor vial devuelve estimaciones separadas de las mediciones. Consulta los [volúmenes y carpetas por servicio](#servicios-en-railway) para desplegar.

## Documentación

| Documento | Contenido |
| --- | --- |
| [ROADMAP.md](ROADMAP.md) | Fases de desarrollo, dependencias y criterios de aceptación |
| [PROJECT_CONTEXT.md](PROJECT_CONTEXT.md) | Especificación original completa |
| [PROJECT_STATUS.md](PROJECT_STATUS.md) | Avance, validaciones y decisiones pendientes |
| [ARCHITECTURE.md](ARCHITECTURE.md) | Servicios, contratos y flujo de datos |
| [docs/adr/](docs/adr/README.md) | Decisiones arquitectónicas |
| [AGENTS.md](AGENTS.md) | Instrucciones de trabajo para Codex |

### Guías por módulo

| Módulo | Guía |
| --- | --- |
| Backend | [API, permisos y telemetría](backend/README.md) |
| Frontend | [Panel, mapas y captura móvil](frontend/README.md) |
| Simulador | [Generación y sincronización de lecturas](simulator/README.md) |
| Reconstrucción | [Estimación de rutas y red vial](reconstruction-service/README.md) |
| Traccar | [Entrada OsmAnd y reenvío](infrastructure/traccar/README.md) |
| PostgreSQL/PostGIS | [Servicio](infrastructure/postgres/README.md) y [entidades, relaciones y flujo de datos](DataBase.md) |
| Redis | [Avisos de procesamiento](infrastructure/redis/README.md) |
| Integración | [Pruebas del flujo GPS](tests/README.md) |

## Ejecución local

Instala Docker con Docker Compose y ejecuta desde la raíz del proyecto. Puedes copiar `.env.example` a `.env` para cambiar la configuración de demo.

```bash
docker compose up --build -d
docker compose ps
```

Abre [FleetTrack local](http://localhost:3000). Las credenciales locales son `admin@fleettrack.local` con `fleettrack-demo` y `driver@fleettrack.local` con `fleettrack-driver`. Las variables `FLEET_PASSWORD` y `FLEET_DRIVER_PASSWORD` permiten elegir otras contraseñas antes de inicializar la base. El simulador obtiene su primera ruta del [extracto versionado de OpenStreetMap para Dublín](reconstruction-service/MAP_DATA.md).

### Previsualizar el diseño de la rama ui

Desde tu copia de FleetTrack, con Docker Desktop en marcha, creá una carpeta de trabajo separada para no cambiar tu checkout actual de `main`:

```powershell
git fetch origin
git worktree add --detach ../FleetTrack-ui origin/ui
cd ../FleetTrack-ui
docker compose -p fleettrack-ui up --build -d
```

Entrá a [FleetTrack local](http://localhost:3000) o [Driver GPS](http://localhost:3000/driver) con las cuentas de demo de arriba. Si el puerto 3000 ya lo ocupa otra copia de FleetTrack, detené primero esa copia. El nombre `fleettrack-ui` separa los contenedores y los volúmenes de la demo. Para detenerla, ejecutá `docker compose -p fleettrack-ui down` en la carpeta de la vista previa. No usa Railway ni modifica producción.

## Probar el GPS del teléfono

- [Página HTTPS Driver GPS](https://frontend-production-6f9f1183.up.railway.app/driver)
- [Dashboard de FleetTrack](https://frontend-production-6f9f1183.up.railway.app/)

En Railway, usa `driver@fleettrack.local` para enviar GPS y `admin@fleettrack.local` para monitorear y administrar. Las contraseñas están en `FLEET_DRIVER_PASSWORD` y `FLEET_PASSWORD`, respectivamente, en el [servicio backend](https://railway.com/project/8312375c-3b03-44f0-a44b-607ef632512b/service/653d7e99-1a3a-4e37-b168-511c7f70a8dd?environmentId=6c8f4a9a-15aa-45a2-a724-b27fac9f2244). La cuenta `admin@fleettrack.local` conserva la contraseña de la antigua cuenta de demo `operator@fleettrack.local`.

1. Abre `/driver` del dominio HTTPS del frontend en el teléfono e inicia sesión con la cuenta de prueba.
2. Toca **Start sharing GPS** y concede permiso de ubicación. Mantén la página en primer plano y la pantalla activa durante la prueba.
3. En el dashboard, busca **Driver phone**. **Confirmed** en la página móvil cuenta las lecturas confirmadas por FleetTrack. **On this phone** cuenta las lecturas pendientes en el navegador.
4. Toca **Stop sharing** al acabar. Las lecturas que ya están en cola siguen sincronizándose mientras la página permanezca abierta.

Para probar recuperación, abre Driver GPS online hasta que indique que se puede reabrir sin conexión. Puedes recargar y luego reanudar manualmente la captura o cerrar una jornada ya conocida. Usa la misma cuenta en el mismo navegador para recuperar pendientes. Sigue el [procedimiento de prueba móvil](tests/README.md#recuperación-móvil) y consulta el [README del frontend](frontend/README.md#recuperar-datos-después-de-un-corte).

El GPS web depende de un contexto seguro. `http://localhost:3000/driver` sirve para comprobar la interfaz en el mismo ordenador. El móvil debe abrir la URL HTTPS de Railway. La creación del dispositivo exige iniciar sesión y cada navegador registra su propia identidad.

### Usar el teléfono como GPS del vehículo asignado

En **Administration → Vehicles**, asigná el vehículo a la cuenta del conductor. Si es su único vehículo asignado y está libre de otro GPS, **Start sharing GPS** en su teléfono lo vincula automáticamente. Al volver a entrar con ese navegador, conserva el vínculo. En **Administration → Devices** y en **Driver GPS** vas a ver el mismo nombre **Driver phone XXXX**. Si ya hay otro GPS, se conserva. Iniciar sesión no activa el seguimiento.

## Planificar y seguir un viaje

En **Administration → Users**, crea cuentas de tipo **Admin** o **Driver**. La cuenta **Driver** se usa también al asignar un conductor a un vehículo o viaje. Los nombres de fichas antiguas sin cuenta aparecen como referencia en la edición de vehículos.

1. Como administrador, abre **Trips**, elige un vehículo y una cuenta de conductor, y registra origen, destino, paradas, instrucciones y horas previstas.
2. Como conductor, abre **Driver GPS → My trips**, selecciona tu asignación y pulsa **Start trip** desde el teléfono que emitirá la ubicación. Activa **Start sharing GPS** para enviar posiciones durante el viaje.
3. Como administrador, selecciona el viaje en **Dispatch board** para ver la última posición registrada dentro del viaje, la hora del punto y las horas previstas y reales.
4. Como conductor, pulsa **Mark arrival** cuando llegues. FleetTrack registra la hora en el servidor. Usa **Stop sharing** para detener la captura.

La estimación se basa en el horario previsto y se ajusta si la salida se retrasa. Consulta las [prioridades](TODO.md) para los siguientes módulos.

El historial del viaje aparece en **Trips** y en **Driver GPS → My trips**. Al planificar, elige el perfil vial del vehículo. Si añades una línea planificada con pares de latitud y longitud, el historial puede señalar lecturas alejadas de esa línea. Los tramos estimados se muestran separados de los puntos observados. Los huecos sin evidencia se muestran como **Unknown**.

### Tablero de despacho

En **Trips → Dispatch board**, filtra por fecha prevista (zona horaria del navegador), conductor o estado. Selecciona un viaje **Scheduled** para editar sus datos, cambiar el horario, reasignar vehículo o conductor, o cancelarlo. El sistema rechaza horarios que se pisan para cualquiera de esos recursos y muestra el motivo del conflicto. Los viajes activos y finalizados no permiten cambios de despacho. Los cancelados permanecen visibles y no pueden iniciarse; **Dispatch history** muestra quién cambió qué y cuándo.

## Ficha del empleado y administración de flota

- **Administration → Users → Employee profile**: registra número de empleado, teléfono, cargo, fecha de ingreso, licencias, permisos y documentos. Los vencimientos se muestran en la ficha; no se envían notificaciones.
- **Administration → Vehicles**: edita matrícula, marca y modelo, vincula flota y conductor, y abre **Permits & documents** para gestionar los registros del vehículo. **Devices** vincula un identificador GPS al vehículo sin cambiar el flujo de Traccar.
- **Driver GPS → My profile and vehicles**: el conductor consulta su ficha, sus propios documentos y los vehículos que tiene asignados en Administración. Puede ver los datos de sus permisos de vehículo, pero no sus archivos.

Los adjuntos PDF, PNG y JPEG (máximo 4 MB) se guardan en PostgreSQL y se descargan con sesión, no por una URL pública. Eliminar un vehículo o usuario con documentos exige quitar los registros primero. Usa datos ficticios en la demo. Antes de guardar documentos reales, define quién puede administrarlos y cómo se retienen en producción y en los respaldos.

## Eficiencia y costes de un viaje

En **Trips → Dispatch board**, selecciona el viaje. En **Trip efficiency** se comparan distancia, duración y paradas del plan con los datos observados. **Edit plan and costs** permite ajustar la distancia prevista e ingresar combustible, peajes y tarifa laboral por separado para la estimación y el registro en euros. Deja en blanco lo que desconozcas e ingresa 0 si no hubo gasto. Las horas registradas se obtienen de jornadas cerradas que coinciden con el viaje.

En **Driver GPS → My trips**, el conductor ve su horario y el avance temporal, junto con la comparación del recorrido. No ve costes. Los tramos estimados se muestran aparte y los huecos no se cuentan como kilómetros medidos. Consulta el [ADR 0007](docs/adr/0007-trip-efficiency.md) para las reglas de cálculo.

## Reproducir rutas

En **Trip history**, elige un dispositivo y ajusta el rango si hace falta. Para un viaje asignado, abre **Trips → Dispatch board → Route history** o **Driver GPS → My trips**. **Play replay**, los eventos anterior/siguiente y el control deslizante recorren el mismo reloj del mapa.

- **Confirmed GPS** y **Recovered GPS** son mediciones. Entre lecturas no aparece una posición inventada.
- **Estimated road path** usa una línea discontinua y un avance aproximado por distancia, no la hora exacta a la que pasó el vehículo.
- **Unknown** conserva el hueco y su explicación, sin dibujar un recorrido. **Replaced estimates** permite consultar una estimación anterior como una capa histórica; las lecturas tardías siguen siendo la evidencia principal.

La [evaluación reproducible](reconstruction-service/README.md#evaluación-reproducible) mide error de distancia, coincidencia de vías y abstención en rutas sintéticas, no precisión en producción.

## Servicios en Railway

En **Overview**, selecciona un dispositivo en el mapa o en la lista para dibujar sus últimas 24 horas con datos. **Route history** abre la vista con filtros de fecha. Los tramos estimados y las conexiones entre lecturas distantes se muestran con líneas discontinuas.

Desplegar dentro de un único proyecto con servicios independientes. Solo el frontend recibe un dominio HTTPS y dirige `/api` y `/ws` a la red privada.

| Servicio | Carpeta | Volumen |
| --- | --- | --- |
| frontend | `frontend/` | — |
| backend | `backend/` | — |
| simulator | `simulator/` | `/data` |
| reconstruction | `reconstruction-service/` | `/data` |
| traccar | `infrastructure/traccar/` | `/opt/traccar/data` |
| postgres | `infrastructure/postgres/` | `/var/lib/postgresql/data` |
| redis | `infrastructure/redis/` | `/data` |

Usa las variables de referencia de Compose y direcciones privadas `<servicio>.railway.internal`. Configura secretos distintos de los de la demo local.

## Prueba de integración GPS

Ejecuta `python tests/integration/phone_gps.py` con los contenedores activos. Para otro entorno, configura `FLEET_TEST_URL`, `FLEET_TEST_EMAIL`, `FLEET_TEST_PASSWORD`, `FLEET_TEST_DRIVER_EMAIL` y `FLEET_TEST_DRIVER_PASSWORD`. La prueba verifica los permisos de ambos usuarios, confirma una lectura enviada por el conductor y comprueba que el administrador la ve una sola vez en el historial.

### Horas de trabajo

El conductor usa Start sharing GPS y Stop sharing para registrar su jornada. ADMIN consulta Work hours y corrige horarios con motivo obligatorio. Cerrar la web no cierra la jornada; reabrirla permite retomarla y sincronizar cierres pendientes. El inicio requiere Internet. Los cortes de señal no descuentan horas.

## Inventario, equipos y compras

En **Inventory → Stock**, creá los artículos del catálogo y los depósitos o ubicaciones de vehículos reales. Registrá una entrada, un traslado o un recuento. El historial conserva quién hizo cada cambio y por qué. Los consumos en una ubicación de vehículo aparecen en **Vehicle consumption costs**.

- **Equipment:** creá un artículo con **Track individual serial numbers**, registrá cada equipo en un depósito y asignalo a un conductor. El conductor confirma recepción y devolución en **My equipment** en `/driver`. Una devolución dañada no vuelve al stock disponible.
- **Purchasing:** creá un proveedor y un pedido indicando artículo, destino, precio en euros y fecha prevista. Registrá solo lo que llegó; lo restante queda pendiente. La app registra el pedido, no lo envía al proveedor.
- **Alerts → Inventory alerts:** muestra existencias por debajo del mínimo configurado, sumadas entre las ubicaciones de la organización. Al reponerlas, el incidente se cierra automáticamente.
