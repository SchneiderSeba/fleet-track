# Prioridades de FleetTrack

1. **Asignación y seguimiento de viajes.** El administrador planifica origen, destino, paradas, instrucciones y horarios. Asigna vehículo y conductor, consulta la última posición y compara hora prevista, estimada y real. El conductor consulta sus asignaciones y registra la salida y la llegada.
2. **Historial de trayectos por vías vehiculares.** Mostrar recorrido, duración, tiempo en movimiento, paradas y desvíos. Distinguir las posiciones medidas de las estimaciones. Ajustar los tramos estimados a vías permitidas para el vehículo y marcar los huecos sin evidencia como `UNKNOWN`. El conductor consulta su propio historial.
3. **Horas de trabajo.** Registrar la jornada desde **Start sharing GPS** hasta **Stop sharing**, con inicio, fin y duración por conductor. Registrar las interrupciones de señal sin cerrar la jornada. Permitir correcciones auditadas y mostrar al conductor sus horas.
4. **Ficha del empleado y administración de flota.** Gestionar datos personales y laborales, licencias, vencimientos, documentos, vehículos, dispositivos y permisos. El conductor consulta su ficha y la información de su vehículo asignado.
5. **Eficiencia y costes.** Comparar kilómetros, duración y paradas previstas y reales. Calcular costes por viaje y kilómetro mediante combustible, peajes y horas de trabajo, distinguiendo costes estimados de registrados. Mostrar al conductor los tiempos previstos y su avance.

6. **Recuperación fiable del GPS en el móvil.** Guardar lecturas y acciones pendientes en una cola persistente; borrarlas solo después de confirmar su registro en el servidor. Recuperar la cola tras recargar o volver a iniciar sesión. En la UI, separar «sin Internet» de «sin señal GPS» y mostrar qué está pendiente y qué ya se confirmó.
   - **Criterio de cierre:** en un móvil real, cortar Internet con la pantalla activa, recargar, reconectar y verificar que cada posición y el cierre de jornada se registran una sola vez. Si faltaron lecturas GPS, conservar el hueco; no prometer captura con la app cerrada.
7. **Tablero de despacho y cambios de asignación.** Editar, reprogramar, reasignar o cancelar un viaje pendiente desde un tablero con filtros por fecha, conductor y estado. Validar solapamientos de conductor y vehículo al guardar y registrar quién cambió qué. Diferenciar las acciones permitidas para viajes pendientes, activos y cerrados.
   - **Criterio de cierre:** si dos administradores intentan asignar el mismo vehículo en horarios solapados, solo se acepta una operación y el tablero explica el conflicto. La cancelación queda en el histórico.
8. **Centro de alertas operativas.** Detectar dispositivos sin conexión, pérdida de GPS y desvíos sostenidos mediante reglas con umbrales configurables. Abrir una alerta por incidente, actualizarla sin duplicados y cerrarla al recuperarse. Mostrar en el panel la duración, última lectura válida y un enlace al viaje o vehículo afectado.
   - **Criterio de cierre:** apagar y reconectar un dispositivo genera un solo incidente en su organización; el operador puede reconocerlo y luego ver su recuperación.
9. **Paradas confirmadas y llegada estimada en ruta.** Definir paradas con ubicación y orden; permitir al conductor confirmar una visita u omitirla con motivo. Diferenciar una visita confirmada de una proximidad sugerida por GPS. Mostrar la próxima parada y un ETA basado en el progreso de la ruta cuando haya datos suficientes; si no, mostrar la estimación del horario como tal.
   - **Criterio de cierre:** pasar cerca de una parada no la marca visitada; si el GPS queda desactualizado, la UI deja de mostrar el ETA de ruta como vigente.
10. **Reproductor de rutas y calidad de reconstrucción.** Añadir una línea de tiempo sincronizada con el mapa para inspeccionar observaciones, tramos recuperados, estimaciones y huecos desconocidos. Mostrar por qué el sistema estimó o se abstuvo. Medir error de distancia, coincidencia vial y tasa de abstención con rutas sintéticas reproducibles.
    - **Criterio de cierre:** al reproducir un tramo ambiguo, se mantiene como `UNKNOWN`; si llegan puntos reales tarde, la UI muestra la medición y permite consultar la estimación reemplazada.

## Estado de implementación

- Puntos 1 y 2 implementados y verificados en integración local.
- Punto 3 implementado: jornadas por usuario DRIVER, interrupciones, consulta propia y correcciones auditadas de ADMIN. Ver [ADR 0006](docs/adr/0006-work-hours.md) para funcionamiento y límites.
- Punto 4 completado: ficha del empleado, licencias y vencimientos, documentos privados, permisos de vehículo y consulta de vehículos asignados. Ver [gestión de flota](README.md#ficha-del-empleado-y-administración-de-flota).
- Punto 5 completado: comparación de distancia, duración y paradas; costes estimados y registrados por viaje y kilómetro; avance temporal del conductor. Ver [ADR 0007](docs/adr/0007-trip-efficiency.md).
- Punto 6 implementado y verificado con pruebas automatizadas: cola persistente, recarga offline, reintentos y estados separados. Falta la [prueba de cierre en un teléfono físico](tests/README.md#recuperación-móvil).
- Punto 7 completado: tablero filtrable, edición y cancelación de pendientes, validación concurrente de recursos y [auditoría de despacho](backend/README.md#despacho-de-viajes).
- Punto 10 completado: [reproductor de rutas](README.md#reproducir-rutas), abstención explicada, estimaciones reemplazadas consultables y [evaluación sintética](reconstruction-service/README.md#evaluación-reproducible).
- Punto 9 completado: paradas ordenadas, visitas u omisiones confirmadas por el conductor, proximidad GPS separada y [ETA con caducidad](frontend/README.md#paradas-de-un-viaje).
- Punto 8 completado: [centro de alertas operativas](frontend/README.md#centro-de-alertas-operativas) con reglas configurables, reconocimiento, recuperación y un incidente por condición.
