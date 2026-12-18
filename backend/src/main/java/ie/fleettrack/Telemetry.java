package ie.fleettrack;

import com.fasterxml.jackson.databind.JsonNode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.List;
import java.util.Map;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/internal")
class Telemetry {
    private final JdbcTemplate db;
    private final TelemetryInbox inbox;
    private final String secret;

    Telemetry(JdbcTemplate db, TelemetryInbox inbox,
              @Value("${FLEET_DEVICE_SECRET}") String secret) {
        this.db = db;
        this.inbox = inbox;
        this.secret = secret;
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
        if (device.isBlank() || device.length() > 200 || event.isBlank() || event.length() > 100) return;
        if (!SimulationCleanup.accepts(db,device,position.path("attributes").path("fleetSimulatorGeneration").asText())) return;
        // Traccar's HTTP receipt only stops transport retries. It does not confirm
        // a position: persistence and terminal rejections are reported separately.
        inbox.receive(device,event,position);
    }

    @PostMapping("/signal")
    @org.springframework.transaction.annotation.Transactional
    void signal(@RequestHeader("X-Fleet-Key") String key, @RequestBody Event event) {
        authenticate(key);
        if (!SimulationCleanup.accepts(db,event.deviceId(),event.generation())) return;
        if (event.gpsStatus() == null || !List.of("VALID", "DEGRADED", "LOST", "UNKNOWN").contains(event.gpsStatus())
            || event.eventId() == null || event.eventId().isBlank() || event.eventId().length() > 100) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        }
        java.time.OffsetDateTime time;
        try { time = TelemetryPosition.timestamp(event.recordedAt()); }
        catch (TelemetryPosition.Invalid invalid) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid GPS signal timestamp");
        }
        db.update("""
            INSERT INTO signal_events SELECT id,?,?,? FROM devices WHERE id=? AND organization_id='demo'
            ON CONFLICT DO NOTHING
            """, event.eventId(), time, event.gpsStatus(), event.deviceId());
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

    @PostMapping("/rejections")
    List<String> rejections(@RequestHeader("X-Fleet-Key") String key, @RequestBody Acks body) {
        authenticate(key);
        validateAckRequest(body);
        return db.query("""
            SELECT event_id FROM telemetry_inbox JOIN devices ON devices.id=device_id
            WHERE device_id=? AND organization_id='demo' AND rejected_at IS NOT NULL AND event_id=ANY(?)
            """, ps -> {
                ps.setString(1,body.deviceId());
                ps.setArray(2,ps.getConnection().createArrayOf("text",body.eventIds().toArray(String[]::new)));
            }, (rs,row) -> rs.getString(1));
    }

    private static void validateAckRequest(Acks body) {
        if (body.eventIds() == null || body.eventIds().size() > 200) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        }
    }

    @PostMapping("/acks")
    List<String> acks(@RequestHeader("X-Fleet-Key") String key, @RequestBody Acks body) {
        authenticate(key);
        validateAckRequest(body);
        return db.query("""
            SELECT event_id FROM telemetry_inbox JOIN devices ON devices.id=device_id
            WHERE device_id=? AND organization_id='demo' AND processed_at IS NOT NULL
              AND rejected_at IS NULL AND event_id=ANY(?)
              AND EXISTS (SELECT 1 FROM gps_positions p
                          WHERE p.device_id=telemetry_inbox.device_id AND p.event_id=telemetry_inbox.event_id)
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

}
