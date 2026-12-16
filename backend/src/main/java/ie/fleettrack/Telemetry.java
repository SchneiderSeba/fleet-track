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
    record Event(String deviceId, String eventId, String recordedAt, String gpsStatus, String generation) {}

    @PostMapping("/devices")
    @org.springframework.transaction.annotation.Transactional
    Map<String,Object> register(@RequestHeader("X-Fleet-Key") String key, @RequestBody Device body) {
        authenticate(key);
        if (body.id() == null || !body.id().matches("sim-[0-9]{3}") ||
            body.label() == null || !body.label().equals(String.format(java.util.Locale.ROOT,
                "Dublin shuttle %02d",Integer.parseInt(body.id().substring(4))))) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        }
        PhoneVehicleLinks.lock(db,"demo");
        if (Boolean.TRUE.equals(db.queryForObject("""
            SELECT EXISTS (SELECT 1 FROM simulation_settings
              WHERE organization_id='demo' AND options->>'state'<>'running')
            """, Boolean.class)) || SimulationCleanup.hasPending(db)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Simulator is not accepting new vehicles");
        }
        var managed = db.queryForList("""
            SELECT state FROM simulator_slots WHERE device_id=?
            """,String.class,body.id());
        if (managed.isEmpty() || "RETIRED".equals(managed.getFirst())) {
            if (Boolean.TRUE.equals(db.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM devices WHERE id=?) OR
                       EXISTS (SELECT 1 FROM vehicles WHERE organization_id='demo' AND id=?)
                """, Boolean.class,body.id(),body.id()))) {
                throw new ResponseStatusException(HttpStatus.CONFLICT,"Reserved simulator ID is already in use");
            }
            db.update("INSERT INTO vehicles (organization_id,id,name,fleet_id) VALUES ('demo',?,?,'dublin')",
                body.id(),body.label());
            db.update("INSERT INTO devices VALUES (?,'demo',?)",body.id(),body.id());
            db.update("""
                INSERT INTO simulator_slots (device_id) VALUES (?)
                ON CONFLICT (device_id) DO UPDATE SET state='ACTIVE' WHERE simulator_slots.state='RETIRED'
                """,body.id());
        }
        var generations=db.queryForList("""
            SELECT s.generation::text AS generation,s.accept_legacy AS legacy FROM simulator_slots s JOIN devices d ON d.id=s.device_id
            WHERE s.device_id=? AND s.state='ACTIVE' AND d.organization_id='demo' AND d.vehicle_id=s.device_id
            """,body.id());
        if (generations.isEmpty()) throw new ResponseStatusException(HttpStatus.CONFLICT,"Simulator association changed");
        return generations.getFirst();
    }

    @GetMapping("/simulation-cleanup")
    List<Map<String,Object>> pendingCleanup(@RequestHeader("X-Fleet-Key") String key) {
        authenticate(key);
        return db.queryForList("""
            SELECT device_id AS id,generation::text AS generation,retiring_generation::text AS retiring_generation,retiring_legacy
            FROM simulator_slots WHERE state='PENDING' ORDER BY device_id
            """);
    }

    record CleanupAck(String generation) {}

    @PostMapping("/simulation-cleanup/{id}/complete")
    void finishCleanup(@RequestHeader("X-Fleet-Key") String key, @PathVariable String id, @RequestBody CleanupAck ack) {
        authenticate(key);
        if (db.update("""
            UPDATE simulator_slots SET state='RETIRED'
            WHERE device_id=? AND state IN ('PENDING','RETIRED') AND generation::text=?
            """,id,ack.generation())==0) throw new ResponseStatusException(HttpStatus.CONFLICT,"Cleanup generation changed");
    }

    @GetMapping(value="/simulation", produces="application/json")
    String simulation(@RequestHeader("X-Fleet-Key") String key) {
        authenticate(key);
        return db.query("SELECT options::text FROM simulation_settings WHERE organization_id='demo'",
            (rs, row) -> rs.getString(1)).stream().findFirst().orElse("{}");
    }

    @PostMapping("/traccar")
    @org.springframework.transaction.annotation.Transactional
    void forward(@RequestHeader("X-Fleet-Key") String key, @RequestBody JsonNode body) {
        authenticate(key);
        String device = body.path("device").path("uniqueId").asText();
        JsonNode position = body.path("position");
        String event = position.path("attributes").path("fleetEventId").asText();
        if (!SimulationCleanup.accepts(db,device,position.path("attributes").path("fleetSimulatorGeneration").asText())) return;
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
    @org.springframework.transaction.annotation.Transactional
    void signal(@RequestHeader("X-Fleet-Key") String key, @RequestBody Event event) {
        authenticate(key);
        if (!SimulationCleanup.accepts(db,event.deviceId(),event.generation())) return;
        if (!List.of("VALID", "DEGRADED", "LOST", "UNKNOWN").contains(event.gpsStatus())) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        }
        db.update("""
            INSERT INTO signal_events SELECT id,?,?,? FROM devices WHERE id=? AND organization_id='demo'
            ON CONFLICT DO NOTHING
            """, event.eventId(), OffsetDateTime.parse(event.recordedAt()), event.gpsStatus(), event.deviceId());
    }

    record Heartbeat(String deviceId, boolean synced, String generation) {}

    @PostMapping("/heartbeat")
    @org.springframework.transaction.annotation.Transactional
    void heartbeat(@RequestHeader("X-Fleet-Key") String key, @RequestBody Heartbeat body) {
        authenticate(key);
        if (!SimulationCleanup.accepts(db,body.deviceId(),body.generation())) return;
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
            // The simulator slot lock prevents this inbox drain from racing a purge.
            if (device.matches("sim-[0-9]{3}")) db.queryForList("""
                SELECT state FROM simulator_slots WHERE device_id=? FOR SHARE
                """,String.class,device);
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
