package ie.fleettrack;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@RestController
class TripHistory {
    static final int GPS_GAP_SECONDS = 30;
    private static final int MAX_POINTS = 20000;
    private final JdbcTemplate db;
    private final ObjectMapper json;
    private final TripEfficiency efficiency;

    TripHistory(JdbcTemplate db, ObjectMapper json, TripEfficiency efficiency) {
        this.db = db;
        this.json = json;
        this.efficiency = efficiency;
    }

    record Window(String device, String profile, OffsetDateTime start, OffsetDateTime closedAt, JsonNode plan,
                  TripEfficiency.Plan comparison, String revision) {}
    record Revision(String revision, String deviceId, boolean closed) {}
    record Point(double latitude, double longitude, OffsetDateTime time, Double speed,
                 String provenance, boolean offRoute, boolean signalGap,
                 boolean simulated, String simulationTrace) {}
    record Stop(OffsetDateTime start, OffsetDateTime end, long seconds) {}
    record Gap(OffsetDateTime start, OffsetDateTime end, String status, JsonNode positions, String reason) {}
    record ReplayAttempt(long id, OffsetDateTime start, OffsetDateTime end, String status,
                         JsonNode positions, String reason, Double qualityScore) {}
    record Interval(OffsetDateTime start, OffsetDateTime end) {}
    record Motion(long movingSeconds,long stoppedSeconds,long transitionSeconds,long unknownSpeedSeconds) {}
    record History(List<Point> points, List<Gap> gaps, List<Stop> stops, JsonNode plannedRoute,
                   String vehicleProfile, long elapsedSeconds, long movingSeconds, long unknownSeconds,
                   boolean truncated, Motion motion, TripEfficiency.Report efficiency, List<ReplayAttempt> replacedEstimates,
                   Revision revision) {}

    @GetMapping("/api/admin/trips/{id}/history")
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    History admin(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID id) {
        return history(jwt, id, null);
    }

    @GetMapping("/api/phone/trips/{id}/history")
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    History driver(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID id) {
        return history(jwt, id, jwt.getSubject());
    }

    @GetMapping("/api/admin/trips/{id}/history-revision")
    Revision adminRevision(@AuthenticationPrincipal Jwt jwt,@PathVariable UUID id) {
        return revision(jwt,id,null);
    }

    @GetMapping("/api/phone/trips/{id}/history-revision")
    Revision driverRevision(@AuthenticationPrincipal Jwt jwt,@PathVariable UUID id) {
        return revision(jwt,id,jwt.getSubject());
    }

    private Revision revision(Jwt jwt,UUID id,String driver) {
        return db.query("""
            SELECT coalesce(r.version,0)::text AS revision,t.gps_device_id,coalesce(t.arrived_at,t.interrupted_at) IS NOT NULL AS closed
            FROM trips t JOIN users u ON u.organization_id=t.organization_id AND u.id=t.driver_user_id
            LEFT JOIN trip_history_revision r ON r.trip_id=t.id
            WHERE t.id=? AND t.organization_id=?
            """ + (driver == null ? "" : " AND u.email=? AND u.role='DRIVER'"),
            (row,index)->new Revision(row.getString("revision"),row.getString("gps_device_id"),row.getBoolean("closed")),
            scope(jwt,id,driver)).stream().findFirst().orElseThrow(()->new ResponseStatusException(HttpStatus.NOT_FOUND));
    }

    private static Object[] scope(Jwt jwt,UUID id,String driver) {
        return driver == null ? new Object[]{id,jwt.getClaimAsString("org")} : new Object[]{id,jwt.getClaimAsString("org"),driver};
    }

    private History history(Jwt jwt, UUID id, String driver) {
        var trips = db.query("""
            SELECT t.gps_device_id,t.vehicle_profile,t.started_at,t.arrived_at,coalesce(t.arrived_at,t.interrupted_at) AS closed_at,ST_AsGeoJSON(t.planned_route) AS route,
                t.organization_id,t.driver_user_id,t.planned_start,t.planned_arrival,
                v.planned_visits,v.visited,v.skipped,v.pending,coalesce(r.version,0)::text AS revision,
                (ST_Length(t.planned_route::geography)/1000)::numeric AS route_km,x.planned_km
            FROM trips t JOIN users u ON u.organization_id=t.organization_id AND u.id=t.driver_user_id
            LEFT JOIN trip_efficiency_inputs x ON x.organization_id=t.organization_id AND x.trip_id=t.id
            LEFT JOIN trip_history_revision r ON r.trip_id=t.id
            CROSS JOIN LATERAL (
                SELECT count(*) AS planned_visits,
                    count(*) FILTER (WHERE outcome='VISITED') AS visited,
                    count(*) FILTER (WHERE outcome='SKIPPED') AS skipped,
                    count(*) FILTER (WHERE outcome IS NULL) AS pending
                FROM trip_stops WHERE trip_id=t.id
            ) v
            WHERE t.id=? AND t.organization_id=?
            """ + (driver == null ? "" : " AND u.email=? AND u.role='DRIVER'"),
            (row, index) -> new Window(row.getString("gps_device_id"), row.getString("vehicle_profile"),
                row.getObject("started_at", OffsetDateTime.class), row.getObject("closed_at", OffsetDateTime.class),
                parse(row.getString("route")),new TripEfficiency.Plan(row.getString("organization_id"),id,
                    row.getLong("driver_user_id"),row.getObject("planned_start",OffsetDateTime.class),
                    row.getObject("planned_arrival",OffsetDateTime.class),row.getObject("started_at",OffsetDateTime.class),
                    row.getObject("arrived_at",OffsetDateTime.class),
                    row.getInt("planned_visits") == 0 ? null : new TripEfficiency.Visits(row.getInt("planned_visits"),
                        row.getInt("visited"),row.getInt("skipped"),row.getInt("pending")),
                    row.getBigDecimal("route_km"),row.getBigDecimal("planned_km")),row.getString("revision")),scope(jwt,id,driver));
        if (trips.isEmpty()) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        Window trip = trips.getFirst();
        if (trip.start() == null) return new History(List.of(),List.of(),List.of(),trip.plan(),trip.profile(),0,0,0,false,
            new Motion(0,0,0,0),efficiency.report(trip.comparison(),null,List.of(),0,null,false,false,driver == null), List.of(),new Revision(trip.revision(),trip.device(),false));
        OffsetDateTime end = trip.closedAt() == null ? OffsetDateTime.now(ZoneOffset.UTC) : trip.closedAt();
        var points = db.query("""
            WITH fixes AS (
                SELECT p.*,lag(p.recorded_at) OVER (ORDER BY p.recorded_at,p.sequence,p.event_id) AS preceding
                FROM gps_positions p
                WHERE p.device_id=? AND p.recorded_at BETWEEN ? AND ?
                ORDER BY p.recorded_at,p.sequence,p.event_id LIMIT ?
            )
            SELECT ST_Y(p.point) AS latitude,ST_X(p.point) AS longitude,p.recorded_at,
                CASE WHEN coalesce(p.speed_measured,p.speed_kmh<>0 OR p.device_id NOT LIKE 'phone-%')
                    THEN p.speed_kmh END AS measured_speed,p.provenance,
                COALESCE(NOT ST_DWithin(t.planned_route::geography,p.point::geography,
                    100 + greatest(0,coalesce(p.accuracy_meters,0))),false) AS off_route,
                EXISTS (SELECT 1 FROM signal_events s WHERE s.device_id=p.device_id AND s.gps_status='LOST'
                    AND s.recorded_at>p.preceding AND s.recorded_at<p.recorded_at) AS signal_gap,
                p.device_id ~ '^sim-[0-9]{3}$' AS simulated,
                CASE WHEN length(trace.value) <= 8192 THEN trace.value END AS simulation_trace
            FROM fixes p JOIN trips t ON t.id=?
            LEFT JOIN telemetry_inbox i ON p.device_id ~ '^sim-[0-9]{3}$'
              AND i.device_id=p.device_id AND i.event_id=p.event_id
            CROSS JOIN LATERAL (VALUES (i.payload->'attributes'->>'fleetRouteTrace')) trace(value)
            ORDER BY p.recorded_at,p.sequence,p.event_id
            """, (row, index) -> new Point(row.getDouble("latitude"),row.getDouble("longitude"),
                row.getObject("recorded_at",OffsetDateTime.class),row.getObject("measured_speed",Double.class),
                row.getString("provenance"),row.getBoolean("off_route"),row.getBoolean("signal_gap"),
                row.getBoolean("simulated"),row.getString("simulation_trace")),
            trip.device(),trip.start(),end,MAX_POINTS+1,id);
        boolean truncated = points.size() > MAX_POINTS;
        points = points.subList(0,Math.min(points.size(),MAX_POINTS));
        Map<Interval,ReplayAttempt> attempts = new HashMap<>();
        var replaced = new ArrayList<ReplayAttempt>();
        if (trip.profile() != null) {
            OffsetDateTime evaluatedEnd = truncated ? points.getLast().time() : end;
            db.query("""
                SELECT id,start_at,end_at,status,result::text,active,EXISTS (
                    SELECT 1 FROM gps_positions p WHERE p.device_id=a.device_id
                    AND p.recorded_at>a.start_at AND p.recorded_at<a.end_at
                ) AS has_inside_fix
                FROM reconstruction_attempts a
                WHERE device_id=? AND start_at>=? AND end_at<=? AND road_profile=?
                  AND (active OR status='SUPERSEDED') ORDER BY start_at,id DESC
                """, row -> {
                    var start = row.getObject("start_at",OffsetDateTime.class);
                    var stop = row.getObject("end_at",OffsetDateTime.class);
                    var status = row.getString("status");
                    JsonNode result = parse(row.getString("result"));
                    JsonNode path = result == null ? null : result.path("positions");
                    if (path == null || !path.isArray() || path.size() < 2
                        || !trip.profile().equals(result.path("vehicleProfile").asText())) path = null;
                    if ("SUPERSEDED".equals(status) || row.getBoolean("has_inside_fix")) {
                        if (path != null && replaced.size() < 200) {
                            replaced.add(new ReplayAttempt(row.getLong("id"),start,stop,"SUPERSEDED",path,
                                "Replaced after GPS fixes arrived inside this window.", score(result)));
                        }
                    } else if (row.getBoolean("active")) {
                        attempts.put(new Interval(start,stop),new ReplayAttempt(row.getLong("id"),start,stop,status,
                            "RECONSTRUCTED".equals(status) ? path : null, reason(status,result), score(result)));
                    }
                }, trip.device(),trip.start(),evaluatedEnd,trip.profile());
        }
        return summarize(trip,end,points,attempts,replaced,truncated,driver == null);
    }

    private static Double score(JsonNode result) {
        return result != null && result.path("qualityScore").isNumber() ? result.path("qualityScore").asDouble() : null;
    }

    private static String reason(String status, JsonNode result) {
        if (result != null && result.path("warnings").isArray() && !result.path("warnings").isEmpty()) {
            return result.path("warnings").get(0).asText();
        }
        if (result != null && result.path("explanation").isTextual()) return result.path("explanation").asText();
        return switch (status) {
            case "RECONSTRUCTED" -> "The road match passed the vehicle profile and geometry checks.";
            case "PENDING" -> "Waiting for a reconstruction attempt. No path is shown.";
            case "FAILED" -> "Reconstruction failed. No path is shown.";
            default -> "There was not enough evidence for a reliable road path.";
        };
    }

    private JsonNode parse(String input) {
        try {
            return input == null ? null : json.readTree(input);
        } catch (com.fasterxml.jackson.core.JsonProcessingException error) {
            throw new IllegalStateException("Invalid stored route JSON", error);
        }
    }

    private History summarize(Window trip, OffsetDateTime end, List<Point> points,
                                     Map<Interval,ReplayAttempt> attempts, List<ReplayAttempt> replaced,
                                     boolean truncated, boolean includeCosts) {
        var gaps = new ArrayList<Gap>();
        var stops = new ArrayList<Stop>();
        long moving = 0, stopped = 0, transition = 0, unknownSpeed = 0, unknown = 0;
        boolean missingSpeed = false;
        int classified = 0;
        double travelled = 0;
        OffsetDateTime stopStart = null;
        if (!points.isEmpty()) {
            unknown += boundaryGap(gaps,trip.start(),points.getFirst().time());
            for (int i=1;i<points.size();i++) {
                Point a = points.get(i-1), b = points.get(i);
                long seconds = seconds(a.time(),b.time());
                var kind = TripMotion.classify(a,b);
                if (kind == TripMotion.Kind.DUPLICATE) continue;
                if (kind == TripMotion.Kind.STOPPED) {
                    if (stopStart == null) stopStart = a.time();
                    stopped += seconds;
                    classified++;
                    continue;
                }
                if (stopStart != null) {
                    addStop(stops,stopStart,a.time());
                    stopStart = null;
                }
                if (kind == TripMotion.Kind.GAP) {
                    ReplayAttempt attempt = attempts.get(new Interval(a.time(),b.time()));
                    JsonNode path = attempt == null ? null : attempt.positions();
                    String explanation = attempt != null && (path != null || !"RECONSTRUCTED".equals(attempt.status()))
                        ? attempt.reason() : trip.profile() == null ? "No vehicle profile was set for this trip."
                        : seconds > 900 ? "This gap exceeds the reconstruction time limit."
                        : "There is no accepted road match between these GPS fixes.";
                    gaps.add(new Gap(a.time(),b.time(),path == null ? "UNKNOWN" : "ESTIMATED",path,explanation));
                    if (path == null) unknown += seconds;
                } else if (kind == TripMotion.Kind.UNKNOWN) {
                    unknownSpeed += seconds;
                    missingSpeed = true;
                } else {
                    if (kind == TripMotion.Kind.MOVING) moving += seconds;
                    else transition += seconds;
                    classified++;
                    travelled += TripEfficiency.distance(a.latitude(),a.longitude(),b.latitude(),b.longitude());
                }
            }
            if (stopStart != null) addStop(stops,stopStart,points.getLast().time());
            if (!truncated) unknown += boundaryGap(gaps,points.getLast().time(),end);
        } else if (end.isAfter(trip.start())) {
            gaps.add(new Gap(trip.start(),end,"UNKNOWN",null,"No GPS fixes are available in this trip window."));
            unknown = seconds(trip.start(),end);
        }
        return new History(points,gaps,stops,trip.plan(),trip.profile(),seconds(trip.start(),end),moving,unknown,truncated,
            new Motion(moving,stopped,transition,unknownSpeed),
            efficiency.report(trip.comparison(),end,gaps,stops.size(),classified == 0 ? null : travelled,
                missingSpeed,truncated,includeCosts), replaced,new Revision(trip.revision(),trip.device(),trip.closedAt()!=null));
    }

    private static long boundaryGap(List<Gap> gaps, OffsetDateTime start, OffsetDateTime end) {
        long duration = seconds(start,end);
        if (duration > GPS_GAP_SECONDS) gaps.add(new Gap(start,end,"UNKNOWN",null,"This gap has no GPS anchor at one end."));
        return duration > GPS_GAP_SECONDS ? duration : 0;
    }

    private static void addStop(List<Stop> stops, OffsetDateTime start, OffsetDateTime end) {
        long duration = seconds(start,end);
        if (duration >= 60) stops.add(new Stop(start,end,duration));
    }

    private static long seconds(OffsetDateTime start, OffsetDateTime end) {
        return Duration.between(start,end).toSeconds();
    }
}
