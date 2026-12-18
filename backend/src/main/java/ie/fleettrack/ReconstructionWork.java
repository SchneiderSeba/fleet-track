package ie.fleettrack;

import java.time.OffsetDateTime;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

@Component
class ReconstructionWork {
    private static final Logger LOG = LoggerFactory.getLogger(ReconstructionWork.class);
    private static final int LIVE_BATCH = 128;
    private static final int SYNC_BATCH = 32;
    private static final int BACKFILL_BATCH = 400;
    private static final long WORK_LOCK = 7_324_901_127L;
    private final JdbcTemplate db;
    private final TransactionTemplate tx;

    ReconstructionWork(JdbcTemplate db, TransactionTemplate tx) {
        this.db=db;
        this.tx=tx;
    }

    private record Cursor(String device, OffsetDateTime through) {}
    private record Batch(OffsetDateTime high, int size) {}
    private long nextMetricsAt;

    private boolean lock() {
        return Boolean.TRUE.equals(db.queryForObject("SELECT pg_try_advisory_xact_lock(?)",Boolean.class,WORK_LOCK));
    }

    @Scheduled(fixedDelayString="${FLEET_RECONSTRUCTION_SCAN_DELAY_MS:3000}")
    void scan() {
        long start = System.nanoTime();
        Integer drained = tx.execute(status -> {
            if (!lock()) return null;

            Integer live = db.queryForObject("""
                WITH picked AS MATERIALIZED (
                    SELECT device_id,anchor_at,is_fix,queued_at FROM reconstruction_work
                    ORDER BY queued_at,device_id,anchor_at,is_fix LIMIT ? FOR UPDATE SKIP LOCKED
                ), result AS MATERIALIZED (
                    SELECT *,reconcile_reconstruction_anchor(device_id,anchor_at,is_fix) AS waiting
                    FROM picked
                ), parked AS (
                    INSERT INTO reconstruction_sync_work(device_id,anchor_at,is_fix,queued_at)
                    SELECT device_id,anchor_at,is_fix,queued_at FROM result WHERE waiting ON CONFLICT DO NOTHING
                ), removed AS (
                    DELETE FROM reconstruction_work q USING result r
                    WHERE (q.device_id,q.anchor_at,q.is_fix)=(r.device_id,r.anchor_at,r.is_fix)
                    RETURNING 1
                )
                SELECT count(*)::int FROM removed
                """,Integer.class,LIVE_BATCH);

            // Never rescan historical fixes just because a phone has not synced.
            Integer ready = db.queryForObject("""
                WITH picked AS MATERIALIZED (
                    SELECT q.device_id,q.anchor_at,q.is_fix FROM device_heartbeat h
                    JOIN reconstruction_sync_work q ON q.device_id=h.device_id
                    WHERE h.synced ORDER BY q.queued_at,q.device_id,q.anchor_at,q.is_fix LIMIT ?
                    FOR UPDATE OF q SKIP LOCKED
                ), result AS MATERIALIZED (
                    SELECT *,reconcile_reconstruction_anchor(device_id,anchor_at,is_fix) AS waiting
                    FROM picked
                ), removed AS (
                    DELETE FROM reconstruction_sync_work q USING result r
                    WHERE (q.device_id,q.anchor_at,q.is_fix)=(r.device_id,r.anchor_at,r.is_fix) AND NOT r.waiting
                    RETURNING 1
                )
                SELECT count(*)::int FROM removed
                """,Integer.class,SYNC_BATCH);
            return live + ready;
        });
        if (drained != null && System.nanoTime() >= nextMetricsAt) {
            var oldest = db.query("""
                SELECT greatest(0,extract(epoch FROM clock_timestamp()-queued_at)::bigint)
                FROM reconstruction_work ORDER BY queued_at,device_id,anchor_at,is_fix LIMIT 1
                """,(rs,row) -> rs.getLong(1));
            LOG.info("Reconstruction scan: jobs={}, elapsed_ms={}, oldest_ready_seconds={}",
                drained,TimeUnit.NANOSECONDS.toMillis(System.nanoTime()-start),oldest.isEmpty()?0:oldest.getFirst());
            nextMetricsAt=System.nanoTime()+TimeUnit.MINUTES.toNanos(1);
        }
    }

    @Scheduled(fixedDelayString="${FLEET_RECONSTRUCTION_BACKFILL_DELAY_MS:15000}")
    void backfill() {
        tx.executeWithoutResult(status -> {
            if (!lock() || Boolean.TRUE.equals(db.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM reconstruction_work OFFSET ? LIMIT 1)
                """,Boolean.class,LIVE_BATCH-1))) return;
            var cursors = db.query("""
                SELECT device_id,through_at FROM reconstruction_backfill
                ORDER BY touched_at,device_id LIMIT 1 FOR UPDATE SKIP LOCKED
                """,(rs,row) -> new Cursor(rs.getString(1),
                    rs.getObject(2,OffsetDateTime.class)));
            if (cursors.isEmpty()) return;
            var cursor = cursors.getFirst();
            // The after_at subquery keeps PostgreSQL's native infinity sentinel
            // out of JDBC conversion. Keyset advances only after staging the batch.
            var result=db.query("""
                WITH fixes AS MATERIALIZED (
                    SELECT DISTINCT p.recorded_at FROM gps_positions p JOIN reconstruction_backfill c
                      ON c.device_id=p.device_id
                    WHERE c.device_id=? AND p.recorded_at>c.after_at AND p.recorded_at<=c.through_at
                    ORDER BY p.recorded_at LIMIT ?
                ), staged AS (
                    INSERT INTO reconstruction_work(device_id,anchor_at,is_fix)
                    SELECT ?,recorded_at,true FROM fixes ON CONFLICT DO NOTHING
                )
                SELECT max(recorded_at),count(*) FROM fixes
                """,(rs,row) -> new Batch(rs.getObject(1,OffsetDateTime.class),rs.getInt(2)),
                cursor.device(),BACKFILL_BATCH,cursor.device()).getFirst();
            var high = result.high();
            if (result.size()<BACKFILL_BATCH || (high!=null && !high.isBefore(cursor.through()))) {
                db.update("DELETE FROM reconstruction_backfill WHERE device_id=?",cursor.device());
            } else {
                db.update("""
                    UPDATE reconstruction_backfill SET after_at=?,touched_at=clock_timestamp() WHERE device_id=?
                    """,high,cursor.device());
            }
        });
    }
}
