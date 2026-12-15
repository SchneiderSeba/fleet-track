# ADR 0006 · Jornadas vinculadas al usuario DRIVER

La migración V7 incorpora `work_shifts`, `work_pulses` y `work_corrections`. Una jornada pertenece al mismo usuario que inicia sesión, dentro de su organización. Una restricción parcial permite una sola jornada abierta por usuario. El inicio usa un UUID persistido en el móvil para tolerar reintentos y se serializa con las correcciones.

Start sharing GPS abre o retoma la jornada con hora del servidor; requiere conexión inicial. Stop sharing captura la hora UTC en el móvil y conserva el cierre pendiente en almacenamiento local hasta confirmación. Cerrar la página, suspender el móvil o perder señal no cierra la jornada. Al volver se retoma la jornada abierta. La aplicación web sigue necesitando estar abierta para capturar GPS.

Mientras hay captura reciente se envía un pulso cada 15 segundos. Intervalos superiores a 60 segundos sin pulso se presentan como interrupciones de señal recibida; no distinguen entre falta de GPS, falta de Internet o suspensión del navegador y no descuentan horas. Se conservan los pulsos originales. No se afirma que estos intervalos representen descanso ni que el usuario haya dejado de trabajar.

Solo ADMIN puede corregir inicio y fin con motivo obligatorio. La transacción registra actor, hora y valores anteriores/nuevos. No se permiten intervalos invertidos, futuros o solapados con otra jornada del usuario. DRIVER solo consulta sus jornadas. Las consultas ADMIN se limitan a su organización. Se muestran las 200 jornadas más recientes; exportación y paginación histórica quedan fuera de este incremento.

```mermaid
flowchart LR
  Start[Start sharing GPS] --> Shift[Jornada abierta]
  Shift --> Pulse[Pulso con captura GPS reciente]
  Pulse --> Gap[Intervalos sin señal mayores a 60 segundos]
  Stop[Stop sharing] --> Queue[Cierre pendiente local]
  Queue --> Closed[Jornada cerrada en PostgreSQL]
  Shift --> Stop
  Closed --> Hours[Duración por conductor]
  Admin[Corrección ADMIN con motivo] --> Audit[Valores anteriores y nuevos]
  Audit --> Hours
```
