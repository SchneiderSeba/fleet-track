package ie.fleettrack;

import java.time.OffsetDateTime;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.http.HttpStatus;

@RestController
class WorkHours {
    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    WorkHours(JdbcTemplate db, TransactionTemplate tx) { this.db=db; this.tx=tx; }
    long uid(Jwt jwt) { return ((Number)jwt.getClaims().get("uid")).longValue(); }
    void own(Jwt jwt, UUID id) {
        if (!Boolean.TRUE.equals(db.queryForObject("SELECT EXISTS(SELECT 1 FROM work_shifts WHERE id=? AND organization_id=? AND user_id=?)",
            Boolean.class,id,jwt.getClaimAsString("org"),uid(jwt)))) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
    }
    @GetMapping({"/api/phone/work-hours", "/api/admin/work-hours"})
    List<Map<String,Object>> list(@AuthenticationPrincipal Jwt jwt) {
        boolean driver="DRIVER".equals(jwt.getClaimAsString("role"));
        var rows=db.queryForList("""
            SELECT s.id,s.organization_id,s.user_id,s.gps_permission_denied,s.closure_received_at,
              to_char(s.started_at AT TIME ZONE 'UTC','YYYY-MM-DD"T"HH24:MI:SS.US"Z"') AS started_at,
              to_char(s.ended_at AT TIME ZONE 'UTC','YYYY-MM-DD"T"HH24:MI:SS.US"Z"') AS ended_at,
              to_char(s.reviewed_at AT TIME ZONE 'UTC','YYYY-MM-DD"T"HH24:MI:SS.US"Z"') AS reviewed_at,
              s.reviewed_by,s.paid_at,s.paid_by,s.payment_reference,coalesce(u.name,u.email) AS driver_name,
              coalesce(original.old_start,s.started_at) AS declared_started_at,
              CASE WHEN original.id IS NULL THEN s.ended_at ELSE original.old_end END AS declared_ended_at,
              extract(epoch FROM (coalesce(s.ended_at,now())-s.started_at))::bigint AS seconds,
              (s.closure_received_at - (CASE WHEN original.id IS NULL THEN s.ended_at ELSE original.old_end END)
                > interval '15 minutes') IS TRUE AS late_closure,
              (coalesce(CASE WHEN original.id IS NULL THEN s.ended_at ELSE original.old_end END,now())
                - coalesce(original.old_start,s.started_at) > interval '16 hours') AS unusual_duration
            FROM work_shifts s JOIN users u ON u.id=s.user_id AND u.organization_id=s.organization_id
            LEFT JOIN LATERAL (
                SELECT id,old_start,old_end FROM work_corrections WHERE shift_id=s.id ORDER BY id LIMIT 1
            ) original ON true
            WHERE s.organization_id=?
            """ + (driver?" AND s.user_id=?":"") + " ORDER BY s.started_at DESC LIMIT 200",
            driver?new Object[]{jwt.getClaimAsString("org"),uid(jwt)}:new Object[]{jwt.getClaimAsString("org")});
        for(var row:rows) {
            var id=row.get("id");
            row.put("interruptions",db.queryForList("""
                WITH marks AS (
                  SELECT started_at AS stamp FROM work_shifts WHERE id=?
                  UNION SELECT p.recorded_at FROM work_pulses p JOIN work_shifts s ON s.id=p.shift_id
                    WHERE s.id=? AND p.recorded_at BETWEEN s.started_at AND coalesce(s.ended_at,now())
                  UNION SELECT coalesce(ended_at,now()) FROM work_shifts WHERE id=?
                ), intervals AS (SELECT stamp,lead(stamp) OVER (ORDER BY stamp) AS next FROM marks)
                SELECT stamp AS last_signal,next AS resumed_at,extract(epoch FROM(next-stamp))::bigint AS seconds
                FROM intervals WHERE next-stamp > interval '60 seconds'
                """,id,id,id));
            row.put("corrections",db.queryForList("SELECT * FROM work_corrections WHERE shift_id=? ORDER BY id",id));
        }
        return rows;
    }
    record Start(UUID id) {}
    @PostMapping("/api/phone/work-hours/start")
    Map<String,Object> start(@AuthenticationPrincipal Jwt jwt,@RequestBody Start body) {
        if(body.id()==null) throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        return tx.execute(status -> {
            db.queryForObject("SELECT id FROM users WHERE id=? FOR UPDATE",Long.class,uid(jwt));
            var existing=db.queryForList("SELECT * FROM work_shifts WHERE user_id=? AND organization_id=? AND (ended_at IS NULL OR id=?) ORDER BY (id=?) DESC",uid(jwt),jwt.getClaimAsString("org"),body.id(),body.id());
            if(!existing.isEmpty()) return existing.getFirst();
            if(db.queryForObject("SELECT count(*) FROM work_shifts WHERE id=?",Long.class,body.id())>0) throw new ResponseStatusException(HttpStatus.CONFLICT);
            db.update("INSERT INTO work_shifts(id,organization_id,user_id) VALUES(?,?,?)",body.id(),jwt.getClaimAsString("org"),uid(jwt));
            return db.queryForMap("SELECT * FROM work_shifts WHERE id=?",body.id());
        });
    }
    @PostMapping("/api/phone/work-hours/{id}/pulse")
    void pulse(@AuthenticationPrincipal Jwt jwt,@PathVariable UUID id) {
        own(jwt,id);
        db.update("INSERT INTO work_pulses(shift_id) SELECT id FROM work_shifts WHERE id=? AND ended_at IS NULL",id);
    }
    @PostMapping("/api/phone/work-hours/{id}/gps-permission-denied")
    void flagPermission(@AuthenticationPrincipal Jwt jwt,@PathVariable UUID id) {
        own(jwt,id);
        db.update("UPDATE work_shifts SET gps_permission_denied=true WHERE id=? AND NOT gps_permission_denied",id);
    }

    record Stop(OffsetDateTime endedAt,Boolean gpsPermissionDenied) {}
    @PostMapping("/api/phone/work-hours/{id}/stop")
    void stop(@AuthenticationPrincipal Jwt jwt,@PathVariable UUID id,@RequestBody Stop body) {
        own(jwt,id);
        if(body.endedAt()==null || body.endedAt().isAfter(OffsetDateTime.now().plusMinutes(2))) throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        int changed=db.update("""
            UPDATE work_shifts SET ended_at=?,closure_received_at=clock_timestamp(),
                gps_permission_denied=gps_permission_denied OR ?
            WHERE id=? AND ended_at IS NULL AND started_at<=?
            """,body.endedAt(),Boolean.TRUE.equals(body.gpsPermissionDenied()),id,body.endedAt());
        if(changed==0) {
            if(Boolean.TRUE.equals(db.queryForObject("SELECT ended_at IS NULL FROM work_shifts WHERE id=?",Boolean.class,id)))
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
            if(Boolean.TRUE.equals(body.gpsPermissionDenied())) flagPermission(jwt,id);
        }
    }
    record Correction(OffsetDateTime startedAt,OffsetDateTime endedAt,String reason) {}
    @PutMapping("/api/admin/work-hours/{id}")
    void correct(@AuthenticationPrincipal Jwt jwt,@PathVariable UUID id,@RequestBody Correction body) {
        if(body.startedAt()==null || body.endedAt()==null || body.endedAt().isBefore(body.startedAt()) || body.endedAt().isAfter(OffsetDateTime.now()) || body.reason()==null || body.reason().isBlank() || body.reason().length()>2000) throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        tx.executeWithoutResult(status -> {
            // Serialize corrections and starts per driver, preventing overlapping paid time.
            var owners=db.queryForList("SELECT user_id FROM work_shifts WHERE id=? AND organization_id=?",id,jwt.getClaimAsString("org"));
            if(owners.isEmpty()) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
            var user=owners.getFirst().get("user_id");
            db.queryForObject("SELECT id FROM users WHERE id=? FOR UPDATE",Long.class,user);
            var old=db.queryForMap("SELECT * FROM work_shifts WHERE id=? FOR UPDATE",id);
            if(old.get("paid_at")!=null) throw new ResponseStatusException(HttpStatus.CONFLICT,"Paid hours cannot be corrected here.");
            if(db.queryForObject("SELECT count(*) FROM work_shifts WHERE user_id=? AND id<>? AND started_at<? AND coalesce(ended_at,'infinity'::timestamptz)>?",Long.class,user,id,body.endedAt(),body.startedAt())>0) throw new ResponseStatusException(HttpStatus.CONFLICT,"Overlaps another shift");
            db.update("INSERT INTO work_corrections(shift_id,actor_id,reason,old_start,old_end,new_start,new_end) VALUES(?,?,?,?,?,?,?)",id,uid(jwt),body.reason().trim(),old.get("started_at"),old.get("ended_at"),body.startedAt(),body.endedAt());
            db.update("UPDATE work_shifts SET started_at=?,ended_at=?,reviewed_at=NULL,reviewed_by=NULL WHERE id=?",
                body.startedAt(),body.endedAt(),id);
        });
    }

    record Review(OffsetDateTime startedAt,OffsetDateTime endedAt) {}
    record Payment(OffsetDateTime reviewedAt,String reference) {}

    @PostMapping("/api/admin/work-hours/{id}/review")
    void review(@AuthenticationPrincipal Jwt jwt,@PathVariable UUID id,@RequestBody Review body) {
        Tracking.requireAdmin(jwt);
        if(body.startedAt()==null || body.endedAt()==null) throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        tx.executeWithoutResult(status -> {
            String org=jwt.getClaimAsString("org");
            var owners=db.queryForList("SELECT user_id FROM work_shifts WHERE id=? AND organization_id=?",Long.class,id,org);
            if(owners.isEmpty()) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
            long user=owners.getFirst();
            db.queryForObject("SELECT id FROM users WHERE id=? FOR UPDATE",Long.class,user);
            int changed=db.update("""
                UPDATE work_shifts s SET reviewed_at=coalesce(reviewed_at,clock_timestamp()),reviewed_by=coalesce(reviewed_by,?)
                WHERE s.organization_id=? AND s.id=? AND s.started_at=? AND s.ended_at=? AND s.ended_at<=now()
                  AND NOT EXISTS (SELECT 1 FROM work_shifts w
                    WHERE w.organization_id=s.organization_id AND w.user_id=s.user_id AND w.id<>s.id
                      AND w.started_at<s.ended_at AND coalesce(w.ended_at,'infinity'::timestamptz)>s.started_at)
                """,uid(jwt),org,id,body.startedAt(),body.endedAt());
            if(changed==0) throw new ResponseStatusException(HttpStatus.CONFLICT,
                "The shift changed, is still open, or overlaps another shift. Reload and verify the hours.");
        });
    }

    @PostMapping("/api/admin/work-hours/{id}/payment")
    void recordPayment(@AuthenticationPrincipal Jwt jwt,@PathVariable UUID id,@RequestBody Payment body) {
        Tracking.requireAdmin(jwt);
        if(body.reviewedAt()==null || body.reference()==null || body.reference().isBlank() || body.reference().strip().length()>160)
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        tx.executeWithoutResult(status -> {
            String org=jwt.getClaimAsString("org");
            var shifts=db.queryForList("SELECT id FROM work_shifts WHERE organization_id=? AND id=? FOR UPDATE",UUID.class,org,id);
            if(shifts.isEmpty()) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
            String reference=body.reference().strip();
            int changed=db.update("""
                UPDATE work_shifts SET paid_at=coalesce(paid_at,clock_timestamp()),paid_by=coalesce(paid_by,?),payment_reference=?
                WHERE organization_id=? AND id=? AND reviewed_at=? AND (paid_at IS NULL OR payment_reference=?)
                """,uid(jwt),reference,org,id,body.reviewedAt(),reference);
            if(changed==0) throw new ResponseStatusException(HttpStatus.CONFLICT,
                "The review changed or a different payment reference is already recorded.");
        });
    }
}
