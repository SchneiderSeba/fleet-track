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
| [style.css](src/style.css) | Estilos y adaptación a pantallas pequeñas |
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

## Horas de trabajo

WorkHours.tsx muestra jornadas, interrupciones y correcciones. Administración accede desde Work hours; el conductor desde My work hours. Driver GPS abre una nueva jornada con conexión y conserva su identificador y hora de cierre en IndexedDB. Un cierre offline se reenvía con su hora original hasta confirmación. Recargar, cerrar la página o cerrar sesión detiene la captura sin cerrar la jornada; se puede reanudar manualmente, o finalizar una jornada local conocida, desde la misma cuenta en el mismo navegador.

## Recuperar datos después de un corte

1. Abre `/driver` con conexión hasta que indique que se puede reabrir sin Internet. El service worker de la compilación de producción guarda solo la página pública y sus archivos estáticos. No guarda respuestas de API, claves ni credenciales.
2. Inicia sesión y comparte GPS en primer plano. Si la red se corta, las lecturas válidas se almacenan antes de enviarse. Solo se retiran tras recibir `committed: true`. El contador de confirmaciones y la cola sobreviven a la recarga y a un nuevo inicio de sesión.
3. Tras recargar, usa **Resume sharing GPS** para volver a capturar o **End shift** para guardar el cierre; sin conexión solo se permite reanudar o cerrar una jornada ya conocida. Cuando vuelve Internet se reintenta automáticamente. Se migran las lecturas y el cierre de la versión anterior; las entradas inválidas se señalan y se conservan aparte de las que pueden continuar.
4. Si la sesión ya no existe o expiró, vuelve a iniciar sesión online con la misma cuenta. No borres los datos del sitio mientras queden lecturas o un cierre pendiente. El navegador no captura GPS con la página cerrada y puede pausar la captura en segundo plano.

Pruebas automatizadas de cola, reintento y caché del shell: `npm run test:phone`. La prueba en un teléfono físico sigue siendo necesaria.
