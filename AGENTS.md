# FleetTrack · Instrucciones de desarrollo

## Antes de cambiar el proyecto

- Consulta [PROJECT_CONTEXT.md](PROJECT_CONTEXT.md) para el alcance original, [PROJECT_STATUS.md](PROJECT_STATUS.md) para el estado verificado y [ROADMAP.md](ROADMAP.md) para el hito en curso. Usa [ARCHITECTURE.md](ARCHITECTURE.md) y los [ADR](docs/adr/README.md) al cambiar contratos o límites entre servicios.
- Trabaja en incrementos verificables de extremo a extremo. Usa contratos explícitos, DTO tipados y migraciones para cambios de esquema. Fija las versiones compatibles tras probar las integraciones reales.
- Usa exclusivamente Traccar y LeuvenMapMatching como motores especializados de tracking y reconstrucción. Mantén Traccar como servicio independiente y documenta cualquier cambio de arquitectura en un ADR.

## Reglas de telemetría y datos

- Normaliza las unidades y almacena tiempos en UTC. Conserva la hora de captura por separado de la de recepción. Mantén la identidad del evento estable en todos los reintentos.
- La cola SQLite solo se vacía mediante confirmación de persistencia en FleetTrack. Las escrituras y los consumidores deben tolerar duplicados, reinicios y eventos fuera de orden.
- Trata la conectividad y la validez GPS como estados independientes. Almacena las posiciones reales por separado de las estimaciones. Preserva el historial al invalidar estimaciones con datos tardíos y representa los huecos sin evidencia como `UNKNOWN`.
- Aísla la verdad de referencia del motor de reconstrucción. Mantén el acceso acotado por organización y por dispositivo, también en WebSockets y tareas asíncronas. Guarda secretos fuera del repositorio.
- Mantén la interfaz en inglés, con etiquetas visibles para diferenciar datos reales, recuperados, estimados y desconocidos.

## Antes de cerrar un hito

- Ejecuta las pruebas del componente y los escenarios de integración afectados. Para cambios de resiliencia, prueba reinicios, duplicados, entregas tardías y fallos simultáneos de Internet y GPS. Para permisos, prueba acceso cruzado entre organizaciones.
- Actualiza [PROJECT_STATUS.md](PROJECT_STATUS.md) con tareas completadas, pruebas ejecutadas, pendientes y bloqueos. Actualiza el README cuando cambien los pasos de instalación o de demo. Registra las decisiones arquitectónicas con sus consecuencias y evidencias.
- En el mismo cambio, registra toda modificación de funcionamiento en el `README.md` de cada módulo afectado, aunque también actualices el README raíz, el TODO o el estado del proyecto.
- Marca las funcionalidades como completadas tras implementarlas y verificarlas. Mantén cambios y commits incrementales.

<!-- context7 -->
## Documentación actual con Context7

Usa `ctx7` cuando el usuario pregunte por una biblioteca, framework, SDK, API, CLI o servicio en la nube, incluidas configuración, sintaxis, migraciones y diagnóstico específico de la herramienta. Prefiérelo a la búsqueda web para documentación de bibliotecas. El refactoring, la escritura de scripts desde cero, la depuración de lógica de negocio, la revisión de código y los conceptos generales de programación quedan fuera de este flujo.

1. Resuelve la biblioteca con `npx ctx7@latest library <nombre> "<consulta>"`. Usa su nombre oficial y elige el ID `/org/project` por coincidencia, relevancia, reputación y calidad del resultado. Omite este paso si el usuario proporciona un ID válido.
2. Ejecuta `npx ctx7@latest docs <id> "<consulta>"` con una consulta concreta por concepto, salvo que se trate de su interacción. Para versiones, usa el ID versionado devuelto por `library`. Limita cada pregunta a tres comandos y evita incluir credenciales o datos sensibles.
3. Usa la documentación obtenida al responder. Si se agota la cuota, indícalo y sugiere `npx ctx7@latest login` o la variable `CONTEXT7_API_KEY`.

Ejecuta Context7 fuera del sandbox predeterminado de Codex. Si un comando falla por DNS o red tras ejecutarlo dentro, reinténtalo fuera del sandbox.
<!-- context7 -->
