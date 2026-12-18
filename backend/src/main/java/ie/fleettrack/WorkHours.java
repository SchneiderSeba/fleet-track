package ie.fleettrack;

import ie.fleettrack.WorkHoursResponses.Cursor;
import ie.fleettrack.WorkHoursResponses.Details;
import ie.fleettrack.WorkHoursResponses.Interruption;
import ie.fleettrack.WorkHoursResponses.LegacyShift;
import ie.fleettrack.WorkHoursResponses.Page;
import ie.fleettrack.WorkHoursResponses.Started;
import ie.fleettrack.WorkHoursResponses.Summary;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.DateTimeException;
import java.time.OffsetDateTime;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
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
    @Transactional(readOnly=true,isolation=Isolation.REPEATABLE_READ)
    List<LegacyShift> list(@AuthenticationPrincipal Jwt jwt) {
        var rows=shifts(jwt,null,null,200);
        if (rows.isEmpty()) return List.of();
        var details=detailsFor(rows.stream().map(Summary::id).toList());
        return rows.stream().map(row -> new LegacyShift(row,
            details.interruptions().getOrDefault(row.id(),List.of()),
            details.corrections().getOrDefault(row.id(),List.of()))).toList();
    }

    @GetMapping({"/api/phone/work-hours/page", "/api/admin/work-hours/page"})
    Page page(@AuthenticationPrincipal Jwt jwt,@RequestParam(defaultValue="25") int limit,
              @RequestParam(required=false) String beforeAt,@RequestParam(required=false) UUID beforeId) {
        if (limit < 1 || limit > 100 || (beforeAt == null) != (beforeId == null))
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"Provide a complete cursor and a limit from 1 to 100.");
        OffsetDateTime at=null;
        if (beforeAt != null) {
            try {
                at=OffsetDateTime.parse(beforeAt);
                if (at.getYear() < 1 || at.getYear() > 9999) throw new DateTimeException("Invalid year");
            } catch (DateTimeException malformed) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"Invalid shift cursor.");
            }
        }
        var rows=shifts(jwt,at,beforeId,limit+1);
        if (rows.size() <= limit) return new Page(rows,null);
        var page=rows.subList(0,limit);
        var last=page.getLast();
        return new Page(page,new Cursor(last.startedAt(),last.id()));
    }

    @GetMapping({"/api/phone/work-hours/{id}/details", "/api/admin/work-hours/{id}/details"})
    @Transactional(readOnly=true,isolation=Isolation.REPEATABLE_READ)
    Details details(@AuthenticationPrincipal Jwt jwt,@PathVariable UUID id) {
        if (isDriver(jwt)) own(jwt,id);
        else if (!Boolean.TRUE.equals(db.queryForObject("""
            SELECT EXISTS (SELECT 1 FROM work_shifts WHERE organization_id=? AND id=?)
            """,Boolean.class,jwt.getClaimAsString("org"),id))) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        var details=detailsFor(List.of(id));
        return new Details(details.interruptions().getOrDefault(id,List.of()),
            details.corrections().getOrDefault(id,List.of()));
    }

    private static boolean isDriver(Jwt jwt) {
        return "DRIVER".equals(jwt.getClaimAsString("role"));
    }

    private List<Summary> shifts(Jwt jwt,OffsetDateTime before,UUID beforeId,int limit) {
        var args=new ArrayList<Object>();
        args.add(jwt.getClaimAsString("org"));
        boolean driver=isDriver(jwt);
        if (driver) args.add(uid(jwt));
        if (before != null) {
            args.add(before);
            args.add(beforeId);
        }
        args.add(limit);
        // Page first, before looking up the original declaration of each returned shift.
        return db.query("""
            WITH page AS MATERIALIZED (
              SELECT * FROM work_shifts WHERE organization_id=?
            """ + (driver ? " AND user_id=?" : "")
                + (before == null ? "" : " AND (started_at,id)<(?,?)") + """
              ORDER BY started_at DESC,id DESC LIMIT ?
            )
            SELECT s.id,s.organization_id,s.user_id,s.gps_permission_denied,s.closure_received_at,
              to_char(s.started_at AT TIME ZONE 'UTC','YYYY-MM-DD"T"HH24:MI:SS.US"Z"') AS started_at,
              to_char(s.ended_at AT TIME ZONE 'UTC','YYYY-MM-DD"T"HH24:MI:SS.US"Z"') AS ended_at,
              to_char(s.reviewed_at AT TIME ZONE 'UTC','YYYY-MM-DD"T"HH24:MI:SS.US"Z"') AS reviewed_at,
              s.reviewed_by,s.paid_at,s.paid_by,s.payment_reference,coalesce(u.name,u.email) AS driver_name,
              coalesce(original.old_start,s.started_at) AS declared_started_at,
              CASE WHEN original.id IS NULL THEN s.ended_at ELSE original.old_end END AS declared_ended_at,
              original.id IS NOT NULL AS has_corrections,
              extract(epoch FROM (coalesce(s.ended_at,now())-s.started_at))::bigint AS seconds,
              (s.closure_received_at - (CASE WHEN original.id IS NULL THEN s.ended_at ELSE original.old_end END)
                > interval '15 minutes') IS TRUE AS late_closure,
              (coalesce(CASE WHEN original.id IS NULL THEN s.ended_at ELSE original.old_end END,now())
                - coalesce(original.old_start,s.started_at) > interval '16 hours') AS unusual_duration
            FROM page s JOIN users u ON u.id=s.user_id AND u.organization_id=s.organization_id
            LEFT JOIN LATERAL (
                SELECT id,old_start,old_end FROM work_corrections WHERE shift_id=s.id ORDER BY id LIMIT 1
            ) original ON true
            ORDER BY s.started_at DESC,s.id DESC
            """,(row,index)->new Summary(row.getObject("id",UUID.class),row.getString("organization_id"),
                row.getLong("user_id"),row.getBoolean("gps_permission_denied"),row.getTimestamp("closure_received_at"),
                row.getString("started_at"),row.getString("ended_at"),row.getString("reviewed_at"),
                row.getObject("reviewed_by",Long.class),row.getTimestamp("paid_at"),row.getObject("paid_by",Long.class),
                row.getString("payment_reference"),row.getString("driver_name"),row.getTimestamp("declared_started_at"),
                row.getTimestamp("declared_ended_at"),row.getBoolean("has_corrections"),row.getLong("seconds"),
                row.getBoolean("late_closure"),row.getBoolean("unusual_duration")),args.toArray());
    }

    private record DetailRows(Map<UUID,List<Interruption>> interruptions,
                              Map<UUID,List<WorkHoursResponses.Correction>> corrections) {}
    private record ShiftInterruption(UUID shiftId, Interruption value) {}

    private DetailRows detailsFor(List<UUID> ids) {
        // IDs were authorized in this read transaction. Use one query per detail type, not per shift.
        String keys="{" + String.join(",",ids.stream().map(UUID::toString).toList()) + "}";
        var interruptions=db.query("""
            WITH selected AS MATERIALIZED (
              SELECT id,started_at,coalesce(ended_at,now()) AS end_at
              FROM work_shifts WHERE id=ANY (?::uuid[])
            ), marks AS (
              SELECT id AS shift_id,started_at AS stamp FROM selected
              UNION SELECT s.id,p.recorded_at FROM selected s JOIN work_pulses p ON p.shift_id=s.id
                AND p.recorded_at BETWEEN s.started_at AND s.end_at
              UNION SELECT id,end_at FROM selected
            ), intervals AS (
              SELECT shift_id,stamp,lead(stamp) OVER (PARTITION BY shift_id ORDER BY stamp) AS next FROM marks
            )
            SELECT shift_id,stamp AS last_signal,next AS resumed_at,
              extract(epoch FROM(next-stamp))::bigint AS seconds
            FROM intervals WHERE next-stamp > interval '60 seconds'
            ORDER BY shift_id,stamp
            """,(row,index)->new ShiftInterruption(row.getObject("shift_id",UUID.class),
                new Interruption(row.getTimestamp("last_signal"),row.getTimestamp("resumed_at"),row.getLong("seconds"))),keys);
        var corrections=db.query("""
            SELECT id,shift_id,actor_id,reason,old_start,old_end,new_start,new_end,created_at
            FROM work_corrections WHERE shift_id=ANY (?::uuid[]) ORDER BY shift_id,id
            """,(row,index)->new WorkHoursResponses.Correction(row.getLong("id"),row.getObject("shift_id",UUID.class),
                row.getLong("actor_id"),row.getString("reason"),row.getTimestamp("old_start"),row.getTimestamp("old_end"),
                row.getTimestamp("new_start"),row.getTimestamp("new_end"),row.getTimestamp("created_at")),keys);
        var interruptionsByShift=new HashMap<UUID,List<Interruption>>();
        var correctionsByShift=new HashMap<UUID,List<WorkHoursResponses.Correction>>();
        for(var row:interruptions) interruptionsByShift.computeIfAbsent(row.shiftId(),key->new ArrayList<>()).add(row.value());
        for(var row:corrections) correctionsByShift.computeIfAbsent(row.shiftId(),key->new ArrayList<>()).add(row);
        return new DetailRows(interruptionsByShift,correctionsByShift);
    }

    private static final String STARTED_COLUMNS = """
        SELECT id,organization_id,user_id,started_at,ended_at,closure_received_at,gps_permission_denied,
               reviewed_at,reviewed_by,paid_at,paid_by,payment_reference FROM work_shifts
        """;

    private Started started(ResultSet row,int index) throws SQLException {
        return new Started(row.getObject("id",UUID.class),row.getString("organization_id"),row.getLong("user_id"),
            row.getTimestamp("started_at"),row.getTimestamp("ended_at"),row.getTimestamp("closure_received_at"),
            row.getBoolean("gps_permission_denied"),row.getTimestamp("reviewed_at"),row.getObject("reviewed_by",Long.class),
            row.getTimestamp("paid_at"),row.getObject("paid_by",Long.class),row.getString("payment_reference"));
    }

    record Start(UUID id) {}
    @PostMapping("/api/phone/work-hours/start")
    Started start(@AuthenticationPrincipal Jwt jwt,@RequestBody Start body) {
        if(body.id()==null) throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        return tx.execute(status -> {
            db.queryForObject("SELECT id FROM users WHERE id=? FOR UPDATE",Long.class,uid(jwt));
            var existing=db.query(STARTED_COLUMNS+"""
                WHERE user_id=? AND organization_id=? AND (ended_at IS NULL OR id=?) ORDER BY (id=?) DESC
                """,this::started,uid(jwt),jwt.getClaimAsString("org"),body.id(),body.id());
            if(!existing.isEmpty()) return existing.getFirst();
            if(db.queryForObject("SELECT count(*) FROM work_shifts WHERE id=?",Long.class,body.id())>0) throw new ResponseStatusException(HttpStatus.CONFLICT);
            db.update("INSERT INTO work_shifts(id,organization_id,user_id) VALUES(?,?,?)",body.id(),jwt.getClaimAsString("org"),uid(jwt));
            return db.queryForObject(STARTED_COLUMNS+"WHERE id=?",this::started,body.id());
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
            var owners=db.queryForList("SELECT user_id FROM work_shifts WHERE id=? AND organization_id=?",Long.class,id,jwt.getClaimAsString("org"));
            if(owners.isEmpty()) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
            long user=owners.getFirst();
            db.queryForObject("SELECT id FROM users WHERE id=? FOR UPDATE",Long.class,user);
            var old=db.queryForObject(STARTED_COLUMNS+"WHERE id=? FOR UPDATE",this::started,id);
            if(old.paidAt()!=null) throw new ResponseStatusException(HttpStatus.CONFLICT,"Paid hours cannot be corrected here.");
            if(db.queryForObject("SELECT count(*) FROM work_shifts WHERE user_id=? AND id<>? AND started_at<? AND coalesce(ended_at,'infinity'::timestamptz)>?",Long.class,user,id,body.endedAt(),body.startedAt())>0) throw new ResponseStatusException(HttpStatus.CONFLICT,"Overlaps another shift");
            db.update("INSERT INTO work_corrections(shift_id,actor_id,reason,old_start,old_end,new_start,new_end) VALUES(?,?,?,?,?,?,?)",id,uid(jwt),body.reason().trim(),old.startedAt(),old.endedAt(),body.startedAt(),body.endedAt());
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
