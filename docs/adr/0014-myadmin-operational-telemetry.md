# ADR 0014 — Telemetría operativa agregada mediante lectura opt-in

Estado: aceptada para esta implementación.

## Contexto
MyAdmin Cloud debe monitorear el estado y rendimiento de FleetTrack sin
observar geolocalización, identidades, viajes o datos de empresa. Las rutas
internas de ingesta permanecen protegidas mediante su propio contrato de
servicio y no deben exponerse públicamente.

## Decisión
El backend solo habilita la lectura agregada `GET /internal/telemetry`
con secreto Bearer independiente y configuración explícita. Nginx autoriza
únicamente ese método y esa ruta de proxy, no los demás endpoints internos.
Se comparan hashes de la credencial; el JWT y la clave de dispositivo no
autorizan la lectura. El colector decide la frecuencia. No se introducen
servicios nuevos, agentes push, migraciones, consultas añadidas ni señales
de salud fabricadas.

Los contadores acumulados se asocian a un UUID de proceso y la latencia se
mantiene en histogramas acotados de memoria con ventana configurable. El
registro de GPS cuenta solo entradas únicas durables y cuarentenas
confirmadas tras commit; no modifica confirmaciones, reintentos o la verdad
de referencia. Las dependencias se observan durante el trabajo existente.

## Consecuencias
El colector distingue un reinicio de un nuevo intervalo. Los datos no son
un histórico auditable de negocio ni indican una lectura GPS válida; pueden
perderse al reiniciar. Sin evidencia reciente, dependencia unknown y
latencia omitida. No se exportan coordenadas, identidades, fotos, payloads
ni etiquetas de ruta fuera del catálogo fijo.
La habilitación y el registro en MyAdmin se gestionan por despliegue; sin
token configurado el endpoint responde 404. La comprobación de seguridad
no requiere modificar datos reales ni exponer backend o servicios privados.

Ver [backend](../../backend/README.md), [frontend](../../frontend/README.md)
y [pruebas locales](../../tests/README.md).
