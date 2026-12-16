# ADR 0008 · Vincular el teléfono sin reasignar su historial

**Estado:** adoptado.

**Contexto.** Un GPS de navegador conserva una identidad estable por cuenta y navegador. Estaba asociado a una ficha independiente, aunque Administración hubiera asignado un vehículo real al conductor. Actualizar directamente `devices.vehicle_id` reasignaría su historial y permitiría que una segunda sesión sustituyera la fuente activa.

**Decisión.** Se conserva la identidad y la asociación base del dispositivo. El inicio de captura puede abrir un período para el único vehículo asignado al conductor autenticado si no tiene otra fuente. Se serializa con las escrituras de asignación de la organización; restricciones parciales impiden vínculos simultáneos para el mismo teléfono o vehículo. La asignación administrativa y el perfil activo prevalecen sobre el inicio de sesión. El GPS de hardware y el dispositivo registrados explícitamente en un viaje mantienen su semántica.

**Consecuencias.** Los puntos y reconstrucciones del vehículo se seleccionan por el período en que ocurrió la captura; los puntos recibidos antes del enlace no pasan al vehículo. El teléfono sigue visible como fuente independiente en el historial fuera de esos períodos. Cambiar navegador no equivale a transferir un dispositivo. No se inicia ubicación ni se crea un registro nuevo con solo iniciar sesión.

**Validación.** Las pruebas de integración cubren navegador repetido, asignación concurrente, GPS fijo, separación de organizaciones y GPS anterior entregado después del enlace.
