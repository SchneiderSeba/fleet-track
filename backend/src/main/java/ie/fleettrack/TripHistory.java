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

    record Window(String device, String profile, OffsetDateTime start, OffsetDateTime arrival, JsonNode plan, TripEfficiency.Plan comparison) {}
    record Point(double latitude, double longitude, OffsetDateTime time, double speed,
                 String provenance, boolean offRoute, boolean signalGap) {}
    record Stop(OffsetDateTime start, OffsetDateTime end, long seconds) {}
    record Gap(OffsetDateTime start, OffsetDateTime end, String status, JsonNode positions) {}
    record Interval(OffsetDateTime start, OffsetDateTime end) {}
    record History(List<Point> points, List<Gap> gaps, List<Stop> stops, JsonNode plannedRoute,
                   String vehicleProfile, long elapsedSeconds, long movingSeconds, long unknownSeconds,
                   boolean truncated, TripEfficiency.Report efficiency) {}

    @GetMapping("/api/admin/trips/{id}/history")
    History admin(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID id) {
        return history(jwt, id, null);
    }

    @GetMapping("/api/phone/trips/{id}/history")
    History driver(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID id) {
        return history(jwt, id, jwt.getSubject());
    }

    private History history(Jwt jwt, UUID id, String driver) {
        var trips = db.query("""
            SELECT t.gps_device_id,t.vehicle_profile,t.started_at,t.arrived_at,ST_AsGeoJSON(t.planned_route) AS route,
                t.organization_id,t.driver_user_id,t.planned_start,t.planned_arrival,jsonb_array_length(t.stops) AS stop_count,
                (ST_Length(t.planned_route::geography)/1000)::numeric AS route_km,x.planned_km
            FROM trips t JOIN users u ON u.organization_id=t.organization_id AND u.id=t.driver_user_id
            LEFT JOIN trip_efficiency_inputs x ON x.organization_id=t.organization_id AND x.trip_id=t.id
            WHERE t.id=? AND t.organization_id=?
            """ + (driver == null ? "" : " AND u.email=? AND u.role='DRIVER'"),
            (row, index) -> new Window(row.getString("gps_device_id"), row.getString("vehicle_profile"),
                row.getObject("started_at", OffsetDateTime.class), row.getObject("arrived_at", OffsetDateTime.class),
                parse(row.getString("route")),new TripEfficiency.Plan(row.getString("organization_id"),id,
                    row.getLong("driver_user_id"),row.getObject("planned_start",OffsetDateTime.class),
                    row.getObject("planned_arrival",OffsetDateTime.class),row.getObject("started_at",OffsetDateTime.class),
                    row.getObject("arrived_at",OffsetDateTime.class),row.getInt("stop_count"),
                    row.getBigDecimal("route_km"),row.getBigDecimal("planned_km"))),
            driver == null ? new Object[]{id,jwt.getClaimAsString("org")} : new Object[]{id,jwt.getClaimAsString("org"),driver});
        if (trips.isEmpty()) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        Window trip = trips.getFirst();
        if (trip.start() == null) return new History(List.of(),List.of(),List.of(),trip.plan(),trip.profile(),0,0,0,false,
            efficiency.report(trip.comparison(),null,List.of(),List.of(),0,false,driver == null));
        OffsetDateTime end = trip.arrival() == null ? OffsetDateTime.now(ZoneOffset.UTC) : trip.arrival();
        var points = db.query("""
            WITH fixes AS (
                SELECT p.*,lag(p.recorded_at) OVER (ORDER BY p.recorded_at,p.sequence,p.event_id) AS preceding
                FROM gps_positions p
                WHERE p.device_id=? AND p.recorded_at BETWEEN ? AND ?
                ORDER BY p.recorded_at,p.sequence,p.event_id LIMIT ?
            )
            SELECT ST_Y(p.point) AS latitude,ST_X(p.point) AS longitude,p.recorded_at,p.speed_kmh,p.provenance,
                COALESCE(NOT ST_DWithin(t.planned_route::geography,p.point::geography,
                    100 + greatest(0,coalesce(p.accuracy_meters,0))),false) AS off_route,
                EXISTS (SELECT 1 FROM signal_events s WHERE s.device_id=p.device_id AND s.gps_status='LOST'
                    AND s.recorded_at>p.preceding AND s.recorded_at<p.recorded_at) AS signal_gap
            FROM fixes p JOIN trips t ON t.id=?
            ORDER BY p.recorded_at,p.sequence,p.event_id
            """, (row, index) -> new Point(row.getDouble("latitude"),row.getDouble("longitude"),
                row.getObject("recorded_at",OffsetDateTime.class),row.getDouble("speed_kmh"),
                row.getString("provenance"),row.getBoolean("off_route"),row.getBoolean("signal_gap")),
            trip.device(),trip.start(),end,MAX_POINTS+1,id);
        boolean truncated = points.size() > MAX_POINTS;
        points = points.subList(0,Math.min(points.size(),MAX_POINTS));
        Map<Interval,JsonNode> estimates = new HashMap<>();
        if (trip.profile() != null) {
            db.query("""
                SELECT start_at,end_at,result->'positions' AS positions FROM reconstruction_attempts
                WHERE device_id=? AND start_at>=? AND end_at<=? AND road_profile=? AND active
                  AND status='RECONSTRUCTED' AND result->>'vehicleProfile'=road_profile
                """, row -> {
                    JsonNode positions = parse(row.getString("positions"));
                    if (positions != null && positions.isArray() && positions.size() >= 2) {
                        estimates.put(new Interval(row.getObject("start_at",OffsetDateTime.class),
                            row.getObject("end_at",OffsetDateTime.class)),positions);
                    }
                }, trip.device(),trip.start(),end,trip.profile());
        }
        return summarize(trip,end,points,estimates,truncated,driver == null);
    }

    private JsonNode parse(String input) {
        try {
            return input == null ? null : json.readTree(input);
        } catch (com.fasterxml.jackson.core.JsonProcessingException error) {
            throw new IllegalStateException("Invalid stored route JSON", error);
        }
    }

    private History summarize(Window trip, OffsetDateTime end, List<Point> points,
                                     Map<Interval,JsonNode> estimates, boolean truncated, boolean includeCosts) {
        var gaps = new ArrayList<Gap>();
        var stops = new ArrayList<Stop>();
        long moving = 0;
        long unknown = 0;
        OffsetDateTime stopStart = null;
        if (!points.isEmpty()) {
            unknown += boundaryGap(gaps,trip.start(),points.getFirst().time());
            for (int i=1;i<points.size();i++) {
                Point a = points.get(i-1), b = points.get(i);
                long seconds = seconds(a.time(),b.time());
                boolean gap = Duration.between(a.time(),b.time()).compareTo(Duration.ofSeconds(GPS_GAP_SECONDS)) > 0
                    || b.signalGap();
                if (!gap && a.speed() <= 3 && b.speed() <= 3) {
                    if (stopStart == null) stopStart = a.time();
                    continue;
                }
                if (stopStart != null) {
                    addStop(stops,stopStart,a.time());
                    stopStart = null;
                }
                if (gap) {
                    JsonNode path = estimates.get(new Interval(a.time(),b.time()));
                    gaps.add(new Gap(a.time(),b.time(),path == null ? "UNKNOWN" : "ESTIMATED",path));
                    if (path == null) unknown += seconds;
                } else if (a.speed() > 3 && b.speed() > 3) {
                    moving += seconds;
                }
            }
            if (stopStart != null) addStop(stops,stopStart,points.getLast().time());
            if (!truncated) unknown += boundaryGap(gaps,points.getLast().time(),end);
        } else if (end.isAfter(trip.start())) {
            gaps.add(new Gap(trip.start(),end,"UNKNOWN",null));
            unknown = seconds(trip.start(),end);
        }
        return new History(points,gaps,stops,trip.plan(),trip.profile(),seconds(trip.start(),end),moving,unknown,truncated,
            efficiency.report(trip.comparison(),end,points,gaps,stops.size(),truncated,includeCosts));
    }

    private static long boundaryGap(List<Gap> gaps, OffsetDateTime start, OffsetDateTime end) {
        long duration = seconds(start,end);
        if (duration > GPS_GAP_SECONDS) gaps.add(new Gap(start,end,"UNKNOWN",null));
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
