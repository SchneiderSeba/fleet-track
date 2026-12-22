package ie.fleettrack;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/admin/alerts")
class OperationalAlerts {
    private final JdbcTemplate db;
    private final Tracking tracking;
    OperationalAlerts(JdbcTemplate db, Tracking tracking) { this.db=db; this.tracking=tracking; }

    record Rules(Integer offlineSeconds,Integer gpsLossSeconds,Integer deviationMeters,Integer deviationSeconds) {}
    record Incident(UUID id,String kind,String deviceName,String vehicleId,String vehicleName,UUID tripId,
                    OffsetDateTime openedAt,OffsetDateTime lastValidAt,OffsetDateTime acknowledgedAt,String acknowledgedBy,
                    OffsetDateTime closedAt,String closedReason) {}

    @Scheduled(fixedDelayString="${FLEET_ALERT_SCAN_MILLIS:5000}", initialDelayString="${FLEET_ALERT_SCAN_MILLIS:5000}")
    void reconcile() {
        db.query("SELECT evaluate_operational_incidents(now())", rows -> {});
    }

    @GetMapping
    List<Incident> incidents(@AuthenticationPrincipal Jwt jwt) {
        Tracking.requireAdmin(jwt);
        return db.query("""
            SELECT i.id,i.kind,fleet_device_label(i.device_id),i.vehicle_id,i.vehicle_name,i.trip_id,
                   i.opened_at,i.last_valid_at,i.acknowledged_at,i.acknowledged_by,i.closed_at,i.closed_reason
            FROM operational_incidents i WHERE i.organization_id=?
            ORDER BY (i.closed_at IS NULL) DESC, i.opened_at DESC,i.id DESC LIMIT 200
            """,(row,n)-> new Incident(row.getObject(1,UUID.class),row.getString(2),row.getString(3),row.getString(4),
                row.getString(5),row.getObject(6,UUID.class),row.getObject(7,OffsetDateTime.class),
                row.getObject(8,OffsetDateTime.class),row.getObject(9,OffsetDateTime.class),row.getString(10),
                row.getObject(11,OffsetDateTime.class),row.getString(12)),jwt.getClaimAsString("org"));
    }

    @GetMapping("/page")
    @Transactional(readOnly=true,isolation=Isolation.REPEATABLE_READ)
    AlertPages.Page<Incident> page(@AuthenticationPrincipal Jwt jwt,
            @RequestParam(defaultValue="all") String status,
            @RequestParam(defaultValue="25") int limit,
            @RequestParam(required=false) String beforeAt,@RequestParam(required=false) UUID beforeId) {
        Tracking.requireAdmin(jwt);
        return AlertPages.read(db,AlertPages.Source.OPERATIONAL,jwt.getClaimAsString("org"),status,limit,beforeAt,beforeId,
            """
            i.id,i.kind,fleet_device_label(i.device_id),i.vehicle_id,i.vehicle_name,i.trip_id,
            i.opened_at,i.last_valid_at,i.acknowledged_at,i.acknowledged_by,i.closed_at,i.closed_reason
            """,(row,n)-> new Incident(row.getObject(1,UUID.class),row.getString(2),row.getString(3),row.getString(4),
                row.getString(5),row.getObject(6,UUID.class),row.getObject(7,OffsetDateTime.class),
                row.getObject(8,OffsetDateTime.class),row.getObject(9,OffsetDateTime.class),row.getString(10),
                row.getObject(11,OffsetDateTime.class),row.getString(12)),i->new AlertPages.Cursor(i.openedAt(),i.id()));
    }

    @GetMapping("/rules")
    Rules rules(@AuthenticationPrincipal Jwt jwt) {
        Tracking.requireAdmin(jwt);
        return db.query("""
            SELECT offline_seconds,gps_loss_seconds,deviation_meters,deviation_seconds
            FROM operational_alert_rules WHERE organization_id=?
            """,(row,n)->new Rules(row.getInt(1),row.getInt(2),row.getInt(3),row.getInt(4)),jwt.getClaimAsString("org"))
            .stream().findFirst().orElseGet(()->new Rules(45,15,100,30));
    }

    @PutMapping("/rules")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Transactional
    void rules(@AuthenticationPrincipal Jwt jwt,@RequestBody Rules rules) {
        Tracking.requireAdmin(jwt);
        if (!between(rules.offlineSeconds(),15,600) || !between(rules.gpsLossSeconds(),5,600)
            || !between(rules.deviationMeters(),25,2000) || !between(rules.deviationSeconds(),10,300))
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"Provide all four alert thresholds within their stated ranges.");
        db.update("""
            INSERT INTO operational_alert_rules VALUES (?,?,?,?,?) ON CONFLICT (organization_id) DO UPDATE SET
            offline_seconds=excluded.offline_seconds,gps_loss_seconds=excluded.gps_loss_seconds,
            deviation_meters=excluded.deviation_meters,deviation_seconds=excluded.deviation_seconds
            """,jwt.getClaimAsString("org"),rules.offlineSeconds(),rules.gpsLossSeconds(),rules.deviationMeters(),rules.deviationSeconds());
        tracking.audit(jwt,"alerts:rules");
    }

    @PostMapping("/{id}/acknowledge")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Transactional
    void acknowledge(@AuthenticationPrincipal Jwt jwt,@PathVariable UUID id) {
        Tracking.requireAdmin(jwt);
        String org=jwt.getClaimAsString("org");
        if (db.update("""
            UPDATE operational_incidents SET acknowledged_at=now(),acknowledged_by=?
            WHERE organization_id=? AND id=? AND acknowledged_at IS NULL AND closed_at IS NULL
            """,jwt.getSubject(),org,id)==1) {
            tracking.audit(jwt,"alerts:acknowledge:"+id);
            return;
        }
        var state=db.query("""
            SELECT acknowledged_at IS NOT NULL FROM operational_incidents WHERE organization_id=? AND id=?
            """,(row,n)->row.getBoolean(1),org,id);
        if (state.isEmpty()) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        if (!state.getFirst()) throw new ResponseStatusException(HttpStatus.CONFLICT,"This incident is already closed.");
    }

    private static boolean between(Integer v,int min,int max) { return v!=null && v>=min && v<=max; }
}
