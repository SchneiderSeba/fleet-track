package ie.fleettrack;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.client.RestClient;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api")
class Tracking {
    private final JdbcTemplate db;
    private final ObjectMapper json;
    private final RestClient reconstructor;

    Tracking(JdbcTemplate db, ObjectMapper json, @Value("${RECONSTRUCTION_URL}") String url) {
        this.db = db;
        this.json = json;
        var client = java.net.http.HttpClient.newBuilder().connectTimeout(java.time.Duration.ofSeconds(3)).build();
        var factory = new org.springframework.http.client.JdkClientHttpRequestFactory(client);
        factory.setReadTimeout(java.time.Duration.ofSeconds(12));
        reconstructor = RestClient.builder().baseUrl(url).requestFactory(factory).build();
    }

    @GetMapping("/vehicles")
    List<Map<String,Object>> vehicles(@AuthenticationPrincipal Jwt jwt) {
        return db.queryForList("""
            SELECT v.id,v.name,coalesce(l.device_id,d.id) AS device_id,
              fleet_device_label(coalesce(l.device_id,d.id)) AS device_name,
              CASE WHEN h.received_at IS NOT NULL THEN greatest(0,extract(epoch FROM now()-h.received_at)*1000)::bigint END AS heartbeat_age_ms,
              moving.device_id IS NOT NULL AS archived_phone,
              EXISTS(SELECT 1 FROM phone_vehicle_links previous
                WHERE previous.organization_id=v.organization_id AND previous.vehicle_id=v.id) AS has_phone_history,
              v.fleet_id,f.name AS fleet,
              ST_Y(p.point) AS latitude,ST_X(p.point) AS longitude,p.speed_kmh,p.heading,p.recorded_at,
              CASE WHEN h.received_at IS NULL OR h.received_at < now()-interval '30 seconds' THEN 'OFFLINE'
                   WHEN h.received_at < now()-interval '12 seconds' THEN 'DELAYED'
                   WHEN NOT h.synced THEN 'SYNCING' ELSE 'ONLINE' END AS connectivity,
              CASE WHEN h.received_at IS NULL OR h.received_at < now()-interval '30 seconds' THEN 'UNKNOWN'
                   ELSE COALESCE(s.gps_status,CASE WHEN p.recorded_at IS NOT NULL THEN 'VALID' ELSE 'UNKNOWN' END) END AS gps
            FROM vehicles v LEFT JOIN fleets f ON f.organization_id=v.organization_id AND f.id=v.fleet_id
            LEFT JOIN devices d ON d.organization_id=v.organization_id AND d.vehicle_id=v.id
            LEFT JOIN phone_vehicle_links l ON l.organization_id=v.organization_id AND l.vehicle_id=v.id AND l.unlinked_at IS NULL
            LEFT JOIN phone_vehicle_links moving ON moving.device_id=d.id AND moving.unlinked_at IS NULL
            LEFT JOIN device_heartbeat h ON h.device_id=coalesce(l.device_id,d.id) AND moving.device_id IS NULL
              AND (l.linked_at IS NULL OR h.received_at>=l.linked_at)
            LEFT JOIN LATERAL (
              SELECT p.* FROM vehicle_device_periods w JOIN gps_positions p ON p.device_id=w.device_id
              WHERE w.organization_id=v.organization_id AND w.vehicle_id=v.id AND w.device_id=coalesce(l.device_id,d.id)
                AND w.period @> p.recorded_at AND (lower_inf(w.period) OR p.received_at>=lower(w.period))
                AND (l.linked_at IS NULL OR p.recorded_at>=l.linked_at)
              ORDER BY p.recorded_at DESC,p.sequence DESC LIMIT 1
            ) p ON true
            LEFT JOIN LATERAL (
              SELECT s.gps_status FROM vehicle_device_periods w JOIN signal_events s ON s.device_id=w.device_id
              WHERE w.organization_id=v.organization_id AND w.vehicle_id=v.id AND w.device_id=coalesce(l.device_id,d.id)
                AND w.period @> s.recorded_at AND (l.linked_at IS NULL OR s.recorded_at>=l.linked_at)
              ORDER BY s.recorded_at DESC LIMIT 1
            ) s ON true
            WHERE v.organization_id=? ORDER BY v.id
            """, jwt.getClaimAsString("org"));
    }

    @GetMapping("/vehicles/{id}/history")
    @org.springframework.transaction.annotation.Transactional(readOnly = true, isolation = org.springframework.transaction.annotation.Isolation.REPEATABLE_READ)
    Map<String,Object> history(@AuthenticationPrincipal Jwt jwt, @PathVariable String id,
        @RequestParam(required=false) OffsetDateTime from, @RequestParam(required=false) OffsetDateTime to) {
        String org = jwt.getClaimAsString("org");
        if (!Boolean.TRUE.equals(db.queryForObject("""
            SELECT EXISTS (SELECT 1 FROM vehicle_device_periods WHERE organization_id=? AND vehicle_id=?)
            """,Boolean.class,org,id))) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        var end = to == null ? OffsetDateTime.now() : to;
        if (from == null && to == null) {
            end = db.queryForObject("""
                SELECT COALESCE(max(p.recorded_at),now()) FROM vehicle_device_periods w
                JOIN gps_positions p ON p.device_id=w.device_id AND w.period @> p.recorded_at
                WHERE w.organization_id=? AND w.vehicle_id=? AND (lower_inf(w.period) OR p.received_at>=lower(w.period))
                """,(rs,row) -> rs.getObject(1,OffsetDateTime.class),org,id);
        }
        var start = from == null ? end.minusHours(24) : from;
        if (!start.isBefore(end)) throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        var positions = db.queryForList("""
            SELECT p.recorded_at,ST_Y(p.point) AS latitude,ST_X(p.point) AS longitude,p.provenance,p.speed_kmh,p.heading,
              w.device_id || ':' || coalesce(lower(w.period)::text,'unbounded') AS source_window,
              w.device_id ~ '^sim-[0-9]{3}$' AS simulated,
              CASE WHEN length(trace.value) <= 8192 THEN trace.value END AS simulation_trace
            FROM vehicle_device_periods w JOIN gps_positions p ON p.device_id=w.device_id AND w.period @> p.recorded_at
            LEFT JOIN telemetry_inbox i ON w.device_id ~ '^sim-[0-9]{3}$'
              AND i.device_id=p.device_id AND i.event_id=p.event_id
            CROSS JOIN LATERAL (VALUES (i.payload->'attributes'->>'fleetRouteTrace')) trace(value)
            WHERE w.organization_id=? AND w.vehicle_id=? AND (lower_inf(w.period) OR p.received_at>=lower(w.period))
              AND p.recorded_at BETWEEN ? AND ?
            ORDER BY p.recorded_at DESC,p.sequence DESC,p.event_id DESC LIMIT 10001
            """,org,id,start,end);
        var gaps = db.queryForList("""
            SELECT id,start_at,end_at,
                CASE WHEN has_inside_fix THEN 'SUPERSEDED' ELSE status END AS status,
                active AND NOT has_inside_fix AS active,result::text AS result
            FROM (SELECT a.*,EXISTS (SELECT 1 FROM gps_positions p WHERE p.device_id=a.device_id
                    AND p.recorded_at>a.start_at AND p.recorded_at<a.end_at) AS has_inside_fix
                  FROM vehicle_device_periods w JOIN reconstruction_attempts a ON a.device_id=w.device_id
                    AND w.period @> a.start_at AND w.period @> a.end_at
                  WHERE w.organization_id=? AND w.vehicle_id=? AND a.end_at>=? AND a.start_at<=?) attempts
            ORDER BY start_at,id
            """,org,id,start,end);
        var signals = db.queryForList("""
            SELECT s.recorded_at,s.gps_status FROM vehicle_device_periods w
            JOIN signal_events s ON s.device_id=w.device_id AND w.period @> s.recorded_at
            WHERE w.organization_id=? AND w.vehicle_id=? AND s.recorded_at BETWEEN ? AND ? ORDER BY s.recorded_at
            """,org,id,start,end);
        return Map.of("positions", positions.subList(0, Math.min(positions.size(), 10000)).reversed(),
            "reconstructions", gaps, "signals", signals, "truncated", positions.size() > 10000);
    }

    @GetMapping("/analytics")
    Map<String,Object> analytics(@AuthenticationPrincipal Jwt jwt) {
        var attempts = db.queryForList("""
            SELECT a.id,w.vehicle_id,a.start_at,a.end_at,a.status,a.active,a.result::text AS result
            FROM reconstruction_attempts a JOIN vehicle_device_periods w ON w.device_id=a.device_id
              AND w.period @> a.start_at AND w.period @> a.end_at
            WHERE w.organization_id=? ORDER BY a.created_at DESC LIMIT 100
            """, jwt.getClaimAsString("org"));
        return Map.of("attempts", attempts);
    }

    @GetMapping("/simulation")
    JsonNode simulation(@AuthenticationPrincipal Jwt jwt) throws Exception {
        var value = db.queryForList("SELECT options::text FROM simulation_settings WHERE organization_id=?",
            String.class, jwt.getClaimAsString("org"));
        return json.readTree(value.isEmpty() ? "{}" : value.getFirst());
    }

    @PutMapping("/simulation")
    @org.springframework.transaction.annotation.Transactional
    void simulation(@AuthenticationPrincipal Jwt jwt, @RequestBody JsonNode options) {
        requireAdmin(jwt);
        if (!"demo".equals(jwt.getClaimAsString("org"))) throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        if (!List.of("running","paused","stopped","reset").contains(options.path("state").asText())
            || options.path("vehicles").asInt() < 1 || options.path("vehicles").asInt() > 100) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        }
        PhoneVehicleLinks.lock(db,"demo");
        if ("running".equals(options.path("state").asText()) && SimulationCleanup.hasPending(db)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Wait for simulator data cleanup to finish before starting");
        }
        db.update("""
            INSERT INTO simulation_settings VALUES (?,?::jsonb,now())
            ON CONFLICT(organization_id) DO UPDATE SET
              options=jsonb_strip_nulls(jsonb_build_object('cleanupToken',simulation_settings.options->'cleanupToken'))
                || (excluded.options - 'cleanupToken'),updated_at=now()
            """, jwt.getClaimAsString("org"), options.toString());
        audit(jwt, "simulation:" + options.path("state").asText());
    }

    static void requireAdmin(Jwt jwt) {
        if (!"ADMIN".equals(jwt.getClaimAsString("role"))) throw new ResponseStatusException(HttpStatus.FORBIDDEN);
    }

    void audit(Jwt jwt, String action) {
        db.update("INSERT INTO audit_logs(organization_id,actor,action) VALUES (?,?,?)",
            jwt.getClaimAsString("org"), jwt.getSubject(), action);
    }

    @Scheduled(fixedDelay = 3000)
    void reconstruct() {
        for (var row : db.queryForList("""
            SELECT a.id,a.device_id,a.road_profile,a.start_at,a.end_at,ST_Y(s.point) AS start_lat,ST_X(s.point) AS start_lon,
              ST_Y(e.point) AS end_lat,ST_X(e.point) AS end_lon,s.speed_kmh AS start_speed,e.speed_kmh AS end_speed,
              extract(epoch FROM a.end_at-a.start_at)::float8 AS duration
            FROM reconstruction_attempts a
            CROSS JOIN LATERAL (SELECT point,speed_kmh FROM gps_positions WHERE device_id=a.device_id
              AND recorded_at=a.start_at LIMIT 1) s
            CROSS JOIN LATERAL (SELECT point,speed_kmh FROM gps_positions WHERE device_id=a.device_id
              AND recorded_at=a.end_at LIMIT 1) e
            WHERE a.active AND a.status='PENDING' AND NOT EXISTS (
                SELECT 1 FROM gps_positions p
                WHERE p.device_id=a.device_id AND p.recorded_at>a.start_at AND p.recorded_at<a.end_at
            )
            ORDER BY a.id LIMIT 4
            """)) {
            try {
                var request = new java.util.HashMap<>(Map.of(
                    "gapId", row.get("id").toString(), "vehicleId", row.get("device_id").toString(),
                    "durationSeconds", row.get("duration"),
                    "startPosition", Map.of("latitude",row.get("start_lat"),"longitude",row.get("start_lon"),"speedKmh",row.get("start_speed")),
                    "endPosition", Map.of("latitude",row.get("end_lat"),"longitude",row.get("end_lon"),"speedKmh",row.get("end_speed"))
                ));
                if (row.get("road_profile") != null) request.put("vehicleProfile",row.get("road_profile"));
                var result = reconstructor.post().uri("/api/v1/reconstruct").body(request).retrieve().body(JsonNode.class);
                if (result != null) db.update("""
                    UPDATE reconstruction_attempts a SET status=?,result=?::jsonb
                    WHERE id=? AND active AND status='PENDING' AND NOT EXISTS (
                        SELECT 1 FROM gps_positions p
                        WHERE p.device_id=a.device_id AND p.recorded_at>a.start_at AND p.recorded_at<a.end_at
                    )
                    """, result.path("status").asText(), result.toString(), row.get("id"));
            } catch (org.springframework.web.client.RestClientException failure) {
                db.update("""
                    UPDATE reconstruction_attempts SET status='FAILED'
                    WHERE id=? AND active AND created_at<now()-interval '2 minutes'
                    """, row.get("id"));
                return;
            }
        }
    }
}
