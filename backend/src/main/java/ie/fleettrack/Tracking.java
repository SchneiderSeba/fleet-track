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
            SELECT v.id,v.name,d.id AS device_id,v.fleet_id,f.name AS fleet,
              ST_Y(p.point) AS latitude,ST_X(p.point) AS longitude,p.speed_kmh,p.heading,p.recorded_at,
              CASE WHEN h.received_at IS NULL OR h.received_at < now()-interval '30 seconds' THEN 'OFFLINE'
                   WHEN h.received_at < now()-interval '12 seconds' THEN 'DELAYED'
                   WHEN NOT h.synced THEN 'SYNCING' ELSE 'ONLINE' END AS connectivity,
              CASE WHEN h.received_at IS NULL OR h.received_at < now()-interval '30 seconds' THEN 'UNKNOWN'
                   ELSE COALESCE(s.gps_status,CASE WHEN p.recorded_at IS NOT NULL THEN 'VALID' ELSE 'UNKNOWN' END) END AS gps
            FROM vehicles v LEFT JOIN fleets f ON f.organization_id=v.organization_id AND f.id=v.fleet_id
            LEFT JOIN devices d ON d.organization_id=v.organization_id AND d.vehicle_id=v.id
            LEFT JOIN device_heartbeat h ON h.device_id=d.id
            LEFT JOIN LATERAL (SELECT * FROM gps_positions WHERE device_id=d.id ORDER BY recorded_at DESC,sequence DESC LIMIT 1) p ON true
            LEFT JOIN LATERAL (SELECT gps_status FROM signal_events WHERE device_id=d.id ORDER BY recorded_at DESC LIMIT 1) s ON true
            WHERE v.organization_id=? ORDER BY v.id
            """, jwt.getClaimAsString("org"));
    }

    @GetMapping("/vehicles/{id}/history")
    @org.springframework.transaction.annotation.Transactional(readOnly = true, isolation = org.springframework.transaction.annotation.Isolation.REPEATABLE_READ)
    Map<String,Object> history(@AuthenticationPrincipal Jwt jwt, @PathVariable String id,
        @RequestParam(required=false) OffsetDateTime from, @RequestParam(required=false) OffsetDateTime to) {
        String org = jwt.getClaimAsString("org");
        var devices = db.queryForList("SELECT id FROM devices WHERE organization_id=? AND vehicle_id=?", String.class, org, id);
        if (devices.isEmpty()) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        String device = devices.getFirst();
        var end = to == null ? OffsetDateTime.now() : to;
        if (from == null && to == null) {
            end = db.queryForObject("""
                SELECT COALESCE(max(recorded_at),now()) FROM gps_positions WHERE device_id=?
                """, (rs, row) -> rs.getObject(1, OffsetDateTime.class), device);
        }
        var start = from == null ? end.minusHours(24) : from;
        if (!start.isBefore(end)) throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        var positions = db.queryForList("""
            SELECT recorded_at,ST_Y(point) AS latitude,ST_X(point) AS longitude,provenance,speed_kmh,heading
            FROM gps_positions WHERE device_id=? AND recorded_at BETWEEN ? AND ?
            ORDER BY recorded_at DESC,sequence DESC,event_id DESC LIMIT 10001
            """, device, start, end);
        var gaps = db.queryForList("""
            SELECT id,start_at,end_at,
                CASE WHEN has_inside_fix THEN 'SUPERSEDED' ELSE status END AS status,
                active AND NOT has_inside_fix AS active,result::text AS result
            FROM (SELECT a.*,EXISTS (SELECT 1 FROM gps_positions p WHERE p.device_id=a.device_id
                    AND p.recorded_at>a.start_at AND p.recorded_at<a.end_at) AS has_inside_fix
                  FROM reconstruction_attempts a WHERE device_id=? AND end_at>=? AND start_at<=?) attempts
            ORDER BY start_at,id
            """, device, start, end);
        var signals = db.queryForList("""
            SELECT recorded_at,gps_status FROM signal_events
            WHERE device_id=? AND recorded_at BETWEEN ? AND ? ORDER BY recorded_at
            """, device, start, end);
        return Map.of("positions", positions.subList(0, Math.min(positions.size(), 10000)).reversed(),
            "reconstructions", gaps, "signals", signals, "truncated", positions.size() > 10000);
    }

    @GetMapping("/analytics")
    Map<String,Object> analytics(@AuthenticationPrincipal Jwt jwt) {
        var attempts = db.queryForList("""
            SELECT a.id,d.vehicle_id,a.start_at,a.end_at,a.status,a.active,a.result::text AS result
            FROM reconstruction_attempts a JOIN devices d ON d.id=a.device_id
            WHERE d.organization_id=? ORDER BY a.created_at DESC LIMIT 100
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
    void simulation(@AuthenticationPrincipal Jwt jwt, @RequestBody JsonNode options) {
        requireAdmin(jwt);
        if (!"demo".equals(jwt.getClaimAsString("org"))) throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        if (!List.of("running","paused","stopped","reset").contains(options.path("state").asText())
            || options.path("vehicles").asInt() < 1 || options.path("vehicles").asInt() > 100) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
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
        db.update("""
            UPDATE reconstruction_attempts a SET status='SUPERSEDED',active=false
            WHERE active AND EXISTS (SELECT 1 FROM gps_positions p
              WHERE p.device_id=a.device_id AND p.recorded_at>a.start_at AND p.recorded_at<a.end_at
            )
            """);
        db.update("""
            INSERT INTO reconstruction_attempts(device_id,start_at,end_at,status)
            SELECT loss.device_id,before.recorded_at,after.recorded_at,'PENDING'
            FROM signal_events loss JOIN device_heartbeat h ON h.device_id=loss.device_id
            CROSS JOIN LATERAL (SELECT recorded_at FROM gps_positions WHERE device_id=loss.device_id
              AND recorded_at<loss.recorded_at ORDER BY recorded_at DESC LIMIT 1) before
            CROSS JOIN LATERAL (SELECT recorded_at FROM signal_events WHERE device_id=loss.device_id
              AND recorded_at>loss.recorded_at AND gps_status='VALID' ORDER BY recorded_at LIMIT 1) restored
            CROSS JOIN LATERAL (SELECT recorded_at FROM gps_positions WHERE device_id=loss.device_id
              AND recorded_at>=restored.recorded_at ORDER BY recorded_at LIMIT 1) after
            WHERE loss.gps_status='LOST' AND h.synced
              AND NOT EXISTS (SELECT 1 FROM gps_positions p WHERE p.device_id=loss.device_id
                  AND p.recorded_at>before.recorded_at AND p.recorded_at<after.recorded_at)
              AND NOT EXISTS (SELECT 1 FROM signal_events earlier WHERE earlier.device_id=loss.device_id
                AND earlier.gps_status='LOST' AND earlier.recorded_at>before.recorded_at AND earlier.recorded_at<loss.recorded_at)
            ON CONFLICT DO NOTHING
            """);
        db.update("""
            INSERT INTO reconstruction_attempts(device_id,start_at,end_at,status,road_profile)
            SELECT device_id,preceding,recorded_at,'PENDING',vehicle_profile
            FROM (
                SELECT t.gps_device_id AS device_id,t.vehicle_profile,p.recorded_at,
                    lag(p.recorded_at) OVER (PARTITION BY t.id ORDER BY p.recorded_at,p.sequence,p.event_id) AS preceding
                FROM trips t JOIN gps_positions p ON p.device_id=t.gps_device_id
                WHERE t.vehicle_profile IS NOT NULL AND p.recorded_at>=t.started_at
                  AND (t.arrived_at IS NULL OR p.recorded_at<=t.arrived_at)
            ) fixes
            WHERE recorded_at>preceding AND recorded_at-preceding<=interval '15 minutes'
              AND (recorded_at-preceding>make_interval(secs => ?) OR EXISTS (
                  SELECT 1 FROM signal_events s WHERE s.device_id=fixes.device_id AND s.gps_status='LOST'
                      AND s.recorded_at>fixes.preceding AND s.recorded_at<fixes.recorded_at))
            ON CONFLICT (device_id,start_at,end_at) WHERE active DO UPDATE
                SET road_profile=excluded.road_profile,status='PENDING',result=NULL,created_at=now()
                WHERE reconstruction_attempts.road_profile IS NULL
            """, TripHistory.GPS_GAP_SECONDS);
        for (var row : db.queryForList("""
            SELECT a.id,a.device_id,a.road_profile,a.start_at,a.end_at,ST_Y(s.point) AS start_lat,ST_X(s.point) AS start_lon,
              ST_Y(e.point) AS end_lat,ST_X(e.point) AS end_lon,s.speed_kmh AS start_speed,e.speed_kmh AS end_speed,
              extract(epoch FROM a.end_at-a.start_at)::float8 AS duration
            FROM reconstruction_attempts a
            CROSS JOIN LATERAL (SELECT point,speed_kmh FROM gps_positions WHERE device_id=a.device_id
              AND recorded_at=a.start_at LIMIT 1) s
            CROSS JOIN LATERAL (SELECT point,speed_kmh FROM gps_positions WHERE device_id=a.device_id
              AND recorded_at=a.end_at LIMIT 1) e
            WHERE a.active AND a.status='PENDING' ORDER BY a.id LIMIT 4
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
                    UPDATE reconstruction_attempts SET status=?,result=?::jsonb WHERE id=? AND active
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
