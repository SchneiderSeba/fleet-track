# Simulador de dispositivos

El [simulador Python](simulator.py) registra vehículos de prueba en Traccar y FleetTrack. Cada vehículo sigue una ruta que entrega el servicio de reconstrucción. El simulador consulta al backend cuántos vehículos debe ejecutar y con qué parámetros.

```mermaid
flowchart LR
    A["Configuración del backend"] --> B["Generación de lecturas"]
    R["Ruta del servicio de reconstrucción"] --> B
    B --> C["Cola SQLite"]
    C -->|"Posiciones"| D["Traccar por OsmAnd"]
    C -->|"Estado GPS"| E["API interna del backend"]
    D --> E
    E -->|"Confirmación por evento"| C
```

- La simulación puede introducir pérdida de Internet, ausencia de señal GPS, ruido, demora y entregas duplicadas. Cada evento en cola conserva su identidad al reintentarse.
- La cola vive en el archivo indicado por `STATE_DB`. Se elimina un evento de la cola cuando el backend confirma su persistencia. El latido del dispositivo indica si quedan lecturas pendientes.
- SQLite también guarda el recorrido de referencia en `ground_truth`. El servicio de reconstrucción recibe un hueco y las observaciones disponibles.
- La migración V3 detuvo la simulación existente y retiró los datos de prueba identificados. El simulador aplica una limpieza única de sus registros de SQLite y dispositivos de demo en Traccar. **Simulation** permite iniciar una nueva ejecución deliberadamente.

Consulta [Compose](../docker-compose.yml) para las direcciones internas y [DataBase.md](../DataBase.md) para el almacenamiento en FleetTrack.
