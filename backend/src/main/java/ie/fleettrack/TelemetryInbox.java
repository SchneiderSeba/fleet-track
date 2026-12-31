package ie.fleettrack;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.data.domain.Range;
import org.springframework.data.redis.connection.Limit;
import org.springframework.data.redis.connection.stream.StreamRecords;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

@Component
class TelemetryInbox {
    private static final String STREAM = "fleettrack:positions";
    private static final Logger LOG = LoggerFactory.getLogger(TelemetryInbox.class);
    private final JdbcTemplate db;
    private final StringRedisTemplate redis;
    private final TransactionTemplate tx;
    private final ObjectMapper json;
    private final MyAdminTelemetry observability;

    TelemetryInbox(JdbcTemplate db, StringRedisTemplate redis, TransactionTemplate tx, ObjectMapper json, MyAdminTelemetry observability) {
        this.db = db;
        this.redis = redis;
        this.tx = tx;
        this.json = json;
        this.observability = observability;
    }

    /** Ingress and quarantine both participate in the callback's existing transaction. */
    void receive(String device, String event, JsonNode position) {
        JsonNode normalized;
        try {
            normalized = json.valueToTree(TelemetryPosition.read(position));
        } catch (TelemetryPosition.Invalid invalid) {
            int inserted = db.update("""
                INSERT INTO telemetry_inbox(device_id,event_id,payload,rejected_at,failure_reason)
                SELECT id,?,?::jsonb,clock_timestamp(),? FROM devices WHERE id=?
                ON CONFLICT DO NOTHING
                """, event, position.toString(), invalid.getMessage(), device);
            if(inserted>0)afterCommitMetric(()->observability.positionIngress(true));
            return;
        }
        int inserted = db.update("""
            INSERT INTO telemetry_inbox(device_id,event_id,payload,normalized_payload)
            SELECT id,?,?::jsonb,?::jsonb FROM devices WHERE id=? ON CONFLICT DO NOTHING
            """, event, position.toString(), normalized.toString(), device);
        if (inserted > 0) TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override public void afterCommit() {
                observability.positionIngress(false);
                try {
                    redis.opsForStream().add(StreamRecords.string(Map.of("device",device,"event",event)).withStreamKey(STREAM));
                    observability.dependency("redis","up");
                } catch (DataAccessException unavailable) {
                    // Redis is a hint; PostgreSQL contains the committed event.
                    observability.dependency("redis","down");
                }
            }
        });
    }

    // Never claim a rolled-back insert/rejection or count an idempotent retry.
    private void afterCommitMetric(Runnable metric){
        if(observability.enabled())TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization(){
            @Override public void afterCommit(){metric.run();}
        });
    }

    record Key(String device, String event) {}
    record Pending(String raw, String normalized, OffsetDateTime deliveredAt) {}

    @Scheduled(fixedDelay = 1000)
    void drain() {
        // Old hints and malformed hints are harmless. PostgreSQL owns retry state.
        try {
            var stream = redis.opsForStream();
            var records = stream.range(STREAM, Range.unbounded(), Limit.limit().count(200));
            if (records != null) for (var entry : records) {
                try {
                    Object device = entry.getValue().get("device"), event = entry.getValue().get("event");
                    if (device instanceof String id && event instanceof String key) processSafely(new Key(id,key));
                } finally {
                    stream.delete(STREAM, entry.getId());
                }
            }
            observability.dependency("redis","up");
        } catch (DataAccessException unavailable) {
            observability.dependency("redis","down");
            // Recover from the durable inbox when Redis is unavailable.
        }
        List<Key> pending;
        try{pending=db.query("""
            SELECT device_id,event_id FROM telemetry_inbox
            WHERE processed_at IS NULL AND rejected_at IS NULL AND next_attempt_at<=now()
            ORDER BY next_attempt_at,delivered_at,device_id,event_id LIMIT 200
            """, (rs, row) -> new Key(rs.getString(1),rs.getString(2)));
            observability.dependency("db","up");
        }catch(DataAccessException unavailable){observability.dependency("db","down");throw unavailable;}
        pending.forEach(this::processSafely);
    }

    private void processSafely(Key key) {
        try {
            tx.executeWithoutResult(status -> persist(key));
        } catch (DataAccessException databaseFailure) {
            // The failed transaction is rolled back before storing retry metadata.
            try {
                db.update("""
                    UPDATE telemetry_inbox
                    SET attempts=attempts+1, last_attempt_at=clock_timestamp(), failure_reason='PERSISTENCE_RETRY',
                        next_attempt_at=clock_timestamp()+make_interval(secs=>least(300, 1 << least(attempts+1,9)))
                    WHERE device_id=? AND event_id=? AND processed_at IS NULL AND rejected_at IS NULL
                      AND next_attempt_at<=now()
                    """, key.device(),key.event());
            } catch (DataAccessException unavailable) {
                // During a database outage the original row stays pending.
                LOG.warn("Could not save telemetry retry state");
            }
        }
    }

    private void persist(Key key) {
        // Lock order matches simulator cleanup, avoiding a race with slot deletion.
        if (key.device().matches("sim-[0-9]{3}")) db.queryForList("""
            SELECT state FROM simulator_slots WHERE device_id=? FOR SHARE
            """, String.class,key.device());
        var rows = db.query("""
            SELECT payload::text,normalized_payload::text,delivered_at FROM telemetry_inbox
            WHERE device_id=? AND event_id=? AND processed_at IS NULL AND rejected_at IS NULL
              AND next_attempt_at<=now() FOR UPDATE SKIP LOCKED
            """, (rs, row) -> new Pending(rs.getString(1),rs.getString(2),rs.getObject(3,OffsetDateTime.class)),
            key.device(),key.event());
        if (rows.isEmpty()) return;
        var pending = rows.getFirst();
        TelemetryPosition fix;
        try {
            fix = pending.normalized() != null ? json.readValue(pending.normalized(),TelemetryPosition.class)
                : TelemetryPosition.read(json.readTree(pending.raw()));
        } catch (TelemetryPosition.Invalid invalid) {
            reject(key, invalid.getMessage());
            return;
        } catch (JsonProcessingException malformed) {
            reject(key, "INVALID_POSITION");
            return;
        }
        String provenance = fix.explicitlyRecovered() || pending.deliveredAt().isAfter(fix.recordedAt().plusSeconds(15))
            ? "RECOVERED" : "CONFIRMED";
        db.update("""
            INSERT INTO gps_positions(device_id,event_id,sequence,recorded_at,received_at,point,
                speed_kmh,heading,accuracy_meters,altitude_meters,provenance,speed_measured)
            VALUES (?,?,?,?,?,ST_SetSRID(ST_MakePoint(?,?),4326),?,?,?,?,?,?)
            ON CONFLICT DO NOTHING
            """, key.device(),key.event(),fix.sequence(),fix.recordedAt(),pending.deliveredAt(),fix.longitude(),fix.latitude(),
            fix.speedKmh(),fix.heading(),fix.accuracy(),fix.altitude(),provenance,fix.hasMeasuredSpeed(key.device()));
        db.update("""
            UPDATE telemetry_inbox SET processed_at=clock_timestamp(),attempts=attempts+1,
                last_attempt_at=clock_timestamp(),failure_reason=NULL WHERE device_id=? AND event_id=?
            """, key.device(),key.event());
    }

    private void reject(Key key, String reason) {
        int rejected=db.update("""
            UPDATE telemetry_inbox SET rejected_at=clock_timestamp(),attempts=attempts+1,
                last_attempt_at=clock_timestamp(),failure_reason=? WHERE device_id=? AND event_id=?
            """, reason,key.device(),key.event());
        if(rejected>0)afterCommitMetric(observability::positionRejected);
    }

    record Diagnostic(String deviceId, String eventId, OffsetDateTime receivedAt, int attempts,
                      OffsetDateTime nextAttempt, OffsetDateTime rejectedAt, String reason) {}

    List<Diagnostic> diagnostics(String organization) {
        return db.query("""
            SELECT i.device_id,i.event_id,i.delivered_at,i.attempts,
                CASE WHEN rejected_at IS NULL THEN next_attempt_at END,rejected_at,failure_reason
            FROM telemetry_inbox i JOIN devices d ON d.id=i.device_id
            WHERE d.organization_id=? AND i.failure_reason IS NOT NULL AND i.processed_at IS NULL
            ORDER BY i.delivered_at DESC,i.device_id,i.event_id LIMIT 100
            """, (rs,row) -> new Diagnostic(rs.getString(1),rs.getString(2),rs.getObject(3,OffsetDateTime.class),
                rs.getInt(4),rs.getObject(5,OffsetDateTime.class),rs.getObject(6,OffsetDateTime.class),rs.getString(7)),
            organization);
    }
}
