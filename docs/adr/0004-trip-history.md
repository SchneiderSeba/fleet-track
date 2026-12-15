# ADR 0004 · Historial por viaje y perfil vial

El historial del viaje toma las mediciones del dispositivo vinculado durante la salida y la llegada. Las posiciones se conservan como se midieron. Los huecos de más de 30 segundos y las pérdidas GPS registradas se muestran como desconocidos hasta disponer de una estimación del grafo para el perfil del viaje. Una reconstrucción anterior sin perfil compatible queda fuera de esta vista.

El tiempo de movimiento suma intervalos con lecturas en ambos extremos a más de 3 km/h. Una parada exige al menos 60 segundos de muestras consecutivas a 3 km/h o menos. La línea planificada es una referencia aportada por el administrador. El desvío se marca cuando una lectura queda a más de 100 metros de esa línea, más el margen de precisión declarado.

Se reutilizan PostGIS y LeuvenMapMatching. El área de estimación sigue limitada al extracto de Dublín. Los perfiles genéricos excluyen restricciones físicas o condicionales que requieren datos adicionales. El resultado puede contener más tramos desconocidos en zonas con restricciones o poca información.
