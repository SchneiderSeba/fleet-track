# Prioridades de FleetTrack

1. **Asignación y seguimiento de viajes.** El administrador planifica origen, destino, paradas, instrucciones y horarios. Asigna vehículo y conductor, consulta la última posición y compara hora prevista, estimada y real. El conductor consulta sus asignaciones y registra la salida y la llegada.
2. **Historial de trayectos por vías vehiculares.** Mostrar recorrido, duración, tiempo en movimiento, paradas y desvíos. Distinguir las posiciones medidas de las estimaciones. Ajustar los tramos estimados a vías permitidas para el vehículo y marcar los huecos sin evidencia como `UNKNOWN`. El conductor consulta su propio historial.
3. **Horas de trabajo.** Registrar la jornada desde **Start sharing GPS** hasta **Stop sharing**, con inicio, fin y duración por conductor. Registrar las interrupciones de señal sin cerrar la jornada. Permitir correcciones auditadas y mostrar al conductor sus horas.
4. **Ficha del empleado y administración de flota.** Gestionar datos personales y laborales, licencias, vencimientos, documentos, vehículos, dispositivos y permisos. El conductor consulta su ficha y la información de su vehículo asignado.
5. **Eficiencia y costes.** Comparar kilómetros, duración y paradas previstas y reales. Calcular costes por viaje y kilómetro mediante combustible, peajes y horas de trabajo, distinguiendo costes estimados de registrados. Mostrar al conductor los tiempos previstos y su avance.

## Estado de implementación

- Puntos 1 y 2 implementados y verificados en integración local.
- Punto 3 implementado: jornadas por usuario DRIVER, interrupciones, consulta propia y correcciones auditadas de ADMIN. Ver [ADR 0006](docs/adr/0006-work-hours.md) para funcionamiento y límites.
- Punto 4 completado: ficha del empleado, licencias y vencimientos, documentos privados, permisos de vehículo y consulta de vehículos asignados. Ver [gestión de flota](README.md#ficha-del-empleado-y-administración-de-flota).
- Punto 5 completado: comparación de distancia, duración y paradas; costes estimados y registrados por viaje y kilómetro; avance temporal del conductor. Ver [ADR 0007](docs/adr/0007-trip-efficiency.md).
