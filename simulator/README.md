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

## Geometría de calle en la simulación

Cada muestra conserva la geometría entre muestras como metadato de Traccar: ejecución, ordinal y vértices viales cruzados. El ruido GPS se aplica solo a lo largo de la arista actual, sin retroceder por ella. Durante pérdida GPS se omiten las posiciones y se avanza el ordinal; al recuperar Internet, la cola conserva la misma geometría y los mismos identificadores. Reiniciar crea una ejecución nueva, no una línea entre el fin anterior y el comienzo nuevo.

Al confirmar una limpieza en la web, el simulador se detiene. El worker procesa únicamente los IDs solicitados: descarta su cola y verdad de referencia en SQLite, elimina el dispositivo simulado correspondiente en la cuenta de Traccar y confirma la limpieza. Si falla la comunicación, reintenta sin borrar otros vehículos. La generación distingue una ejecución posterior de los reenvíos anteriores; un dispositivo de Traccar con identidad discordante no se elimina.

Con V23, la cola conserva todas las entregas pendientes hasta que el backend
confirma la posición o informa una cuarentena terminal por separado. Estas
lecturas rechazadas dejan de reintentarse en el simulador, pero no se contabilizan
como posiciones confirmadas y se conservan en el inbox de PostgreSQL.
