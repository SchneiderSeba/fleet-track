package ie.fleettrack;

import com.fasterxml.jackson.databind.JsonNode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.data.redis.connection.stream.StreamRecords;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/internal")
class Telemetry {
    private final JdbcTemplate db;
    private final StringRedisTemplate redis;
    private final TransactionTemplate tx;
    private final String secret;

    Telemetry(JdbcTemplate db, StringRedisTemplate redis, TransactionTemplate tx,
              @Value("${FLEET_DEVICE_SECRET}") String secret) {
        this.db = db;
        this.redis = redis;
        this.tx = tx;
        this.secret = secret;
    }

    @Bean ApplicationRunner seed(BCryptPasswordEncoder passwords,
        @Value("${FLEET_PASSWORD}") String password,
        @Value("${FLEET_DRIVER_PASSWORD:}") String driverPassword) {
        return args -> tx.executeWithoutResult(status -> {
            db.update("INSERT INTO organizations VALUES ('demo', 'Dublin Operations') ON CONFLICT DO NOTHING");
            db.update("INSERT INTO fleets VALUES ('demo', 'dublin', 'Dublin fleet') ON CONFLICT DO NOTHING");
            db.update("""
                INSERT INTO users (organization_id,email,password_hash,role)
                VALUES ('demo','admin@fleettrack.local',?,'ADMIN') ON CONFLICT DO NOTHING
                """, passwords.encode(password));
            if (!driverPassword.isBlank()) {
                db.update("""
                    INSERT INTO users (organization_id,email,password_hash,role)
                    VALUES ('demo','driver@fleettrack.local',?,'DRIVER') ON CONFLICT DO NOTHING
                    """, passwords.encode(driverPassword));
            }
        });
    }

    private void authenticate(String supplied) {
        if (!MessageDigest.isEqual(secret.getBytes(StandardCharsets.UTF_8),
            supplied.getBytes(StandardCharsets.UTF_8))) throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);
    }

    record Device(String id, String label) {}
    record Event(String deviceId, String eventId, String recordedAt, String gpsStatus) {}

    @PostMapping("/devices")
    void register(@RequestHeader("X-Fleet-Key") String key, @RequestBody Device body) {
        authenticate(key);
        if (body.id() == null || !body.id().matches("sim-[0-9]{3}") ||
            body.label() == null || body.label().length() > 80) throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        tx.executeWithoutResult(status -> {
            if (Boolean.TRUE.equals(db.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM simulation_settings
                  WHERE organization_id='demo' AND options->>'state'='stopped')
                """, Boolean.class))) throw new ResponseStatusException(HttpStatus.CONFLICT, "Simulator is stopped");
            db.update("INSERT INTO vehicles (organization_id,id,name,fleet_id) VALUES ('demo',?,?,'dublin') ON CONFLICT DO NOTHING",
                body.id(), body.label());
            db.update("INSERT INTO devices VALUES (?,'demo',?) ON CONFLICT DO NOTHING", body.id(), body.id());
        });
    }

    @GetMapping(value="/simulation", produces="application/json")
    String simulation(@RequestHeader("X-Fleet-Key") String key) {
        authenticate(key);
        return db.query("SELECT options::text FROM simulation_settings WHERE organization_id='demo'",
            (rs, row) -> rs.getString(1)).stream().findFirst().orElse("{}");
    }

    @PostMapping("/traccar")
    void forward(@RequestHeader("X-Fleet-Key") String key, @RequestBody JsonNode body) {
        authenticate(key);
        String device = body.path("device").path("uniqueId").asText();
        JsonNode position = body.path("position");
        String event = position.path("attributes").path("fleetEventId").asText();
        if (event.isBlank() || event.length() > 100 || !position.path("valid").asBoolean()) return;
        double latitude = position.path("latitude").asDouble(Double.NaN);
        double longitude = position.path("longitude").asDouble(Double.NaN);
        if (!(Math.abs(latitude) <= 90 && Math.abs(longitude) <= 180)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        }
        if (db.update("""
            INSERT INTO telemetry_inbox(device_id,event_id,payload)
            SELECT id,?,?::jsonb FROM devices WHERE id=?
            ON CONFLICT DO NOTHING
            """, event, position.toString(), device) > 0) {
            try {
                redis.opsForStream().add(StreamRecords.string(Map.of("device", device, "event", event))
                    .withStreamKey("fleettrack:positions"));
            } catch (org.springframework.dao.DataAccessException unavailable) {
                // The durable inbox remains available for reconciliation.
            }
        }
    }

    @PostMapping("/signal")
    void signal(@RequestHeader("X-Fleet-Key") String key, @RequestBody Event event) {
        authenticate(key);
        if (!List.of("VALID", "DEGRADED", "LOST", "UNKNOWN").contains(event.gpsStatus())) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        }
        db.update("""
            INSERT INTO signal_events SELECT id,?,?,? FROM devices WHERE id=? AND organization_id='demo'
            ON CONFLICT DO NOTHING
            """, event.eventId(), OffsetDateTime.parse(event.recordedAt()), event.gpsStatus(), event.deviceId());
    }

    record Heartbeat(String deviceId, boolean synced) {}

    @PostMapping("/heartbeat")
    void heartbeat(@RequestHeader("X-Fleet-Key") String key, @RequestBody Heartbeat body) {
        authenticate(key);
        db.update("""
            INSERT INTO device_heartbeat SELECT id,?,now() FROM devices WHERE id=? AND organization_id='demo'
            ON CONFLICT(device_id) DO UPDATE SET synced=excluded.synced,received_at=excluded.received_at
            """, body.synced(), body.deviceId());
    }

    record Acks(String deviceId, List<String> eventIds) {}

    @PostMapping("/acks")
    List<String> acks(@RequestHeader("X-Fleet-Key") String key, @RequestBody Acks body) {
        authenticate(key);
        if (body.eventIds() == null || body.eventIds().size() > 200) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        }
        return db.query("""
            SELECT event_id FROM telemetry_inbox JOIN devices ON devices.id=device_id
            WHERE device_id=? AND organization_id='demo' AND processed_at IS NOT NULL AND event_id=ANY(?)
            UNION ALL
            SELECT event_id FROM signal_events JOIN devices ON devices.id=device_id
            WHERE device_id=? AND organization_id='demo' AND event_id=ANY(?)
            """, ps -> {
                var ids = ps.getConnection().createArrayOf("text", body.eventIds().toArray(String[]::new));
                ps.setString(1, body.deviceId());
                ps.setArray(2, ids);
                ps.setString(3, body.deviceId());
                ps.setArray(4, ids);
            }, (rs, row) -> rs.getString(1));
    }

    @Scheduled(fixedDelay = 1000)
    void drain() {
        try {
            var stream = redis.opsForStream();
            var records = stream.range("fleettrack:positions", org.springframework.data.domain.Range.unbounded(),
                org.springframework.data.redis.connection.Limit.limit().count(200));
            if (records != null) {
                for (var entry : records) {
                    process(entry.getValue().get("device").toString(), entry.getValue().get("event").toString());
                    stream.delete("fleettrack:positions", entry.getId());
                }
            }
        } catch (org.springframework.dao.DataAccessException unavailable) {
            // Continue with the durable inbox if Redis is unavailable.
        }
        db.queryForList("""
            SELECT device_id,event_id FROM telemetry_inbox
            WHERE processed_at IS NULL ORDER BY delivered_at LIMIT 200
            """).forEach(row -> process((String) row.get("device_id"), (String) row.get("event_id")));
    }

    private void process(String device, String event) {
        tx.executeWithoutResult(status -> {
            db.update("""
                INSERT INTO gps_positions
                SELECT device_id,event_id,COALESCE((payload->'attributes'->>'fleetSequence')::numeric::bigint,0),
                    (payload->>'fixTime')::timestamptz,delivered_at,
                    ST_SetSRID(ST_MakePoint((payload->>'longitude')::float8,(payload->>'latitude')::float8),4326),
                    (payload->>'speed')::float8*1.852,(payload->>'course')::float8,
                    (payload->>'accuracy')::float8,(payload->>'altitude')::float8,
                    CASE WHEN delivered_at-(payload->>'fixTime')::timestamptz > interval '15 seconds'
                    OR payload->'attributes'->>'fleetRecovered' IN ('1','1.0','true')
                    THEN 'RECOVERED' ELSE 'CONFIRMED' END
                FROM telemetry_inbox WHERE device_id=? AND event_id=? AND processed_at IS NULL
                ON CONFLICT DO NOTHING
                """, device, event);
            db.update("UPDATE telemetry_inbox SET processed_at=? WHERE device_id=? AND event_id=? AND processed_at IS NULL",
                java.sql.Timestamp.from(Instant.now()), device, event);
        });
    }
}
