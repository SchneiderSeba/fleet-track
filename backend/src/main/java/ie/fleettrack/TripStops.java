package ie.fleettrack;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@RestController
class TripStops {
    private final JdbcTemplate db;
    TripStops(JdbcTemplate db) { this.db = db; }

    record Location(String name, Double latitude, Double longitude) {}
    record Plan(Integer version, List<Location> stops) {}
    record Resolution(String outcome, String reason) {}
    record Stop(int ordinal, String name, double latitude, double longitude,
                String outcome, OffsetDateTime resolvedAt, String reason, OffsetDateTime nearbyUntil) {}
    record Progress(List<Stop> stops, OffsetDateTime routeEta, OffsetDateTime validUntil) {}
    private record Trip(int version, boolean scheduled, boolean active) {}
    private record Eta(OffsetDateTime arrival, OffsetDateTime validUntil) {}

    private Trip trip(Jwt jwt, UUID id, boolean driver, boolean lock) {
        return db.query("""
            SELECT t.dispatch_version,
              t.started_at IS NULL AND t.cancelled_at IS NULL,
              t.started_at IS NOT NULL AND t.arrived_at IS NULL AND t.cancelled_at IS NULL
            FROM trips t
            JOIN users u ON u.id=t.driver_user_id AND u.organization_id=t.organization_id
            WHERE t.id=? AND t.organization_id=?
            """ + (driver ? " AND u.email=? AND u.role='DRIVER'" : "") + (lock ? " FOR UPDATE OF t" : ""),
            (r,i) -> new Trip(r.getInt(1),r.getBoolean(2),r.getBoolean(3)),
            driver ? new Object[]{id,jwt.getClaimAsString("org"),jwt.getSubject()} : new Object[]{id,jwt.getClaimAsString("org")})
            .stream().findFirst().orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
    }

    @GetMapping("/api/admin/trips/{id}/stops")
    @Transactional(readOnly=true,isolation=Isolation.REPEATABLE_READ)
    Progress admin(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID id) {
        trip(jwt,id,false,false);
        return progress(id);
    }

    @GetMapping("/api/phone/trips/{id}/stops")
    @Transactional(readOnly=true,isolation=Isolation.REPEATABLE_READ)
    Progress driver(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID id) {
        trip(jwt,id,true,false);
        return progress(id);
    }

    @PutMapping("/api/admin/trips/{id}/stops")
    @Transactional
    void edit(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID id, @RequestBody Plan plan) {
        if (plan.version()==null || plan.stops()==null || plan.stops().size()>25
            || plan.stops().stream().anyMatch(s -> s==null || s.name()==null || s.name().isBlank()
                || s.name().length()>250 || s.name().lines().count()!=1 || !coordinate(s.latitude(),90) || !coordinate(s.longitude(),180))) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Provide up to 25 named stops with valid coordinates.");
        }
        Trip trip = trip(jwt,id,false,true);
        if (!trip.scheduled() || trip.version()!=plan.version()) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "The trip changed. Reload before editing stops.");
        }
        db.update("DELETE FROM trip_stops WHERE trip_id=?",id);
        int ordinal=0;
        for (Location s : plan.stops()) {
            db.update("INSERT INTO trip_stops(trip_id,ordinal,name,latitude,longitude) VALUES (?,?,?,?,?)",
                id,++ordinal,s.name().strip(),s.latitude(),s.longitude());
        }
        db.update("UPDATE trips SET dispatch_version=dispatch_version+1 WHERE id=?",id);
    }

    private static boolean coordinate(Double value, double max) {
        return value!=null && Double.isFinite(value) && Math.abs(value)<=max;
    }

    @PostMapping("/api/phone/trips/{id}/stops/{ordinal}")
    @Transactional
    void resolve(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID id, @PathVariable int ordinal,
                 @RequestBody Resolution action) {
        String reason = action.reason()==null ? null : action.reason().strip();
        boolean skipped = "SKIPPED".equals(action.outcome());
        if (skipped ? reason==null || reason.isBlank() || reason.length()>500
                    : !"VISITED".equals(action.outcome()) || reason!=null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Select a valid outcome; skipping requires a reason.");
        }
        if (!trip(jwt,id,true,true).active()) throw new ResponseStatusException(HttpStatus.CONFLICT, "Trip is not active.");
        int updated = db.update("""
            UPDATE trip_stops SET outcome=?,reason=?,resolved_at=now()
            WHERE trip_id=? AND ordinal=? AND outcome IS NULL
            """,action.outcome(),reason,id,ordinal);
        if (updated==0 && db.queryForList("""
            SELECT ordinal FROM trip_stops WHERE trip_id=? AND ordinal=? AND outcome=?
            AND reason IS NOT DISTINCT FROM CAST(? AS text)
            """,Integer.class,id,ordinal,action.outcome(),reason).isEmpty()) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Stop is no longer available.");
        }
    }

    private Progress progress(UUID id) {
        List<Stop> stops = db.query("""
            SELECT s.*, CASE WHEN s.outcome IS NULL AND
                ST_DWithin(fix.point::geography,ST_SetSRID(ST_MakePoint(s.longitude,s.latitude),4326)::geography,75) THEN fix.recorded_at+interval '30 seconds' END AS nearby_until
            FROM trip_stops s JOIN trips t ON t.id=s.trip_id
            LEFT JOIN LATERAL (
                SELECT p.point,p.recorded_at FROM gps_positions p
                WHERE p.device_id=t.gps_device_id AND p.recorded_at>=t.started_at
                  AND p.recorded_at BETWEEN now()-interval '30 seconds' AND now()
                  AND t.arrived_at IS NULL AND t.cancelled_at IS NULL
                ORDER BY p.recorded_at DESC,p.sequence DESC LIMIT 1
            ) fix ON true
            WHERE s.trip_id=? ORDER BY s.ordinal
            """,(r,i)->new Stop(r.getInt("ordinal"),r.getString("name"),r.getDouble("latitude"),r.getDouble("longitude"),
                r.getString("outcome"),r.getObject("resolved_at",OffsetDateTime.class),r.getString("reason"),r.getObject("nearby_until",OffsetDateTime.class)),id);
        // Only use fresh raw observations projected onto a non-self-crossing planned line.
        // Never substitute a straight line from the vehicle to its destination.
        Eta eta = db.query("""
            WITH route AS (
                SELECT t.gps_device_id,t.started_at,ST_Transform(t.planned_route,3857) AS line
                FROM trips t WHERE t.id=? AND t.started_at IS NOT NULL AND t.arrived_at IS NULL AND t.cancelled_at IS NULL
                    AND t.planned_route IS NOT NULL AND ST_IsSimple(t.planned_route)
                    AND NOT ST_IsClosed(t.planned_route) AND NOT ST_IsEmpty(t.planned_route)
                    AND ST_YMin(t.planned_route)>-85 AND ST_YMax(t.planned_route)<85
            ), samples AS (
                SELECT p.recorded_at,p.sequence,r.line,ST_Transform(p.point,3857) AS point
                FROM route r JOIN gps_positions p ON p.device_id=r.gps_device_id
                WHERE p.recorded_at>=r.started_at AND p.recorded_at BETWEEN now()-interval '120 seconds' AND now()
                  AND abs(ST_Y(p.point))<85
                ORDER BY p.recorded_at DESC,p.sequence DESC LIMIT 2
            ), projected AS (
                SELECT recorded_at, ST_LineLocatePoint(line,point) AS fraction, ST_Length(line) AS length,
                    ST_Distance(line,point) AS offset_metres,
                    row_number() OVER (ORDER BY recorded_at DESC,sequence DESC) AS sample
                FROM samples
            ), motion AS (
                SELECT a.recorded_at AS observed, a.fraction, a.length,
                    (a.fraction-b.fraction)*a.length AS advanced,
                    extract(epoch FROM a.recorded_at-b.recorded_at) AS seconds
                FROM projected a JOIN projected b ON a.sample=1 AND b.sample=2
                WHERE a.recorded_at>now()-interval '30 seconds' AND a.fraction<1
                    AND a.offset_metres<=65 AND b.offset_metres<=65
            )
            SELECT observed+make_interval(secs => (1-fraction)*length*seconds/NULLIF(advanced,0)) AS arrival,
                   observed+interval '30 seconds' AS expires
            FROM motion WHERE seconds>=5 AND advanced>=30 AND advanced/NULLIF(seconds,0)<=75
                AND (1-fraction)*length*seconds/NULLIF(advanced,0) BETWEEN 0 AND 21600
            """,(r,i)->new Eta(r.getObject(1,OffsetDateTime.class),r.getObject(2,OffsetDateTime.class)),id)
            .stream().findFirst().orElse(null);
        return new Progress(stops,eta==null?null:eta.arrival(),eta==null?null:eta.validUntil());
    }
}
