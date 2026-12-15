# Frontend de FleetTrack

La aplicación React y TypeScript ofrece el panel web de flota y la interfaz móvil **Driver GPS**. Vite compila la aplicación y Nginx sirve los archivos estáticos y reenvía `/api` y `/ws` al backend.

| Archivo | Responsabilidad |
| --- | --- |
| [main.tsx](src/main.tsx) | Inicio de sesión, navegación, mapa, historial, analítica y controles de simulación |
| [Phone.tsx](src/Phone.tsx) | Captura de ubicación y cola persistente en el navegador |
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

- **Driver GPS** usa la geolocalización del navegador. La captura requiere permiso del usuario y funciona mientras la página puede ejecutarse. La cola conserva los eventos sin confirmar y los reenvía al recuperar conexión. Cerrar la página detiene la captura.
- **Overview** muestra la última lectura y dibuja el recorrido al seleccionar un dispositivo. **Trip history** permite elegir fechas. Los puntos reales y recuperados se distinguen de las estimaciones y de los intervalos sin cobertura.
- El WebSocket avisa al panel cuándo recargar la flota. El panel consulta por intervalos si el WebSocket se desconecta. Las imágenes del mapa provienen de OpenStreetMap.
- **Administration** gestiona el inventario y los usuarios. El backend autoriza cada operación.

Para compilar la interfaz, ejecuta `npm ci` y `npm run build` en esta carpeta. Para probarla con el backend, usa la [ejecución local](../README.md#ejecución-local).

## Horas de trabajo

WorkHours.tsx muestra jornadas, interrupciones y correcciones. Administración accede desde Work hours; el conductor desde My work hours. Phone.tsx abre la jornada antes de capturar y conserva el cierre pendiente en localStorage hasta confirmación. Reabrir la página online permite sincronizarlo. Cerrar el navegador conserva la jornada abierta.
