# Prioridades de FleetTrack

1. **Asignaci贸n y seguimiento de viajes.** El administrador planifica origen, destino, paradas, instrucciones y horarios. Asigna veh铆culo y conductor, consulta la 煤ltima posici贸n y compara hora prevista, estimada y real. El conductor consulta sus asignaciones y registra la salida y la llegada.
2. **Historial de trayectos por v铆as vehiculares.** Mostrar recorrido, duraci贸n, tiempo en movimiento, paradas y desv铆os. Distinguir las posiciones medidas de las estimaciones. Ajustar los tramos estimados a v铆as permitidas para el veh铆culo y marcar los huecos sin evidencia como `UNKNOWN`. El conductor consulta su propio historial.
3. **Horas de trabajo.** Registrar la jornada desde **Start sharing GPS** hasta **Stop sharing**, con inicio, fin y duraci贸n por conductor. Registrar las interrupciones de se帽al sin cerrar la jornada. Permitir correcciones auditadas y mostrar al conductor sus horas.
4. **Ficha del empleado y administraci贸n de flota.** Gestionar datos personales y laborales, licencias, vencimientos, documentos, veh铆culos, dispositivos y permisos. El conductor consulta su ficha y la informaci贸n de su veh铆culo asignado.
5. **Eficiencia y costes.** Comparar kil贸metros, duraci贸n y paradas previstas y reales. Calcular costes por viaje y kil贸metro mediante combustible, peajes y horas de trabajo, distinguiendo costes estimados de registrados. Mostrar al conductor los tiempos previstos y su avance.

## Estado de implementaci髇

- Puntos 1 y 2 implementados y verificados en integraci髇 local.
- Punto 3 implementado: jornadas por usuario DRIVER, interrupciones, consulta propia y correcciones auditadas de ADMIN. Ver [ADR 0006](docs/adr/0006-work-hours.md) para funcionamiento y l韒ites.
- Puntos 4 y 5 pendientes.
