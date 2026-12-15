package ie.fleettrack;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@RestController
class Trips {
    private final JdbcTemplate db;
    private final ObjectMapper json;
    private final Tracking tracking;

    Trips(JdbcTemplate db, ObjectMapper json, Tracking tracking) {
        this.db = db;
        this.json = json;
        this.tracking = tracking;
    }

    record Plan(String vehicleId, long driverUserId, String origin, String destination, List<String> stops,
                String instructions, OffsetDateTime plannedStart, OffsetDateTime plannedArrival,
                String vehicleProfile, List<Coordinate> plannedRoute) {}
    record Coordinate(Double latitude, Double longitude) {}
    record Start(UUID browser) {}
    record Assignment(UUID id, String vehicleName, String origin, String destination,
        List<String> stops, String instructions, OffsetDateTime plannedStart, OffsetDateTime plannedArrival,
        OffsetDateTime estimatedArrival, OffsetDateTime startedAt, OffsetDateTime arrivedAt) {}
    record Fix(double latitude, double longitude, OffsetDateTime recordedAt) {}
    record MonitoredTrip(Assignment assignment, String driverEmail, Fix lastFix) {}

    private static final String ASSIGNMENT_COLUMNS = """
        t.*,v.name AS vehicle_name,u.email AS driver_email,
            t.planned_arrival + greatest(t.started_at-t.planned_start, interval '0') AS estimated_arrival
        """;
    private static final String ASSIGNMENT_FROM = """
        FROM trips t
        JOIN vehicles v ON v.organization_id=t.organization_id AND v.id=t.vehicle_id
        JOIN users u ON u.organization_id=t.organization_id AND u.id=t.driver_user_id
        """;

    private Assignment assignment(java.sql.ResultSet row) throws java.sql.SQLException {
        try {
            return new Assignment(row.getObject("id", UUID.class), row.getString("vehicle_name"),
                row.getString("origin"), row.getString("destination"),
                List.of(json.readValue(row.getString("stops"), String[].class)), row.getString("instructions"),
                row.getObject("planned_start", OffsetDateTime.class), row.getObject("planned_arrival", OffsetDateTime.class),
                row.getObject("estimated_arrival", OffsetDateTime.class), row.getObject("started_at", OffsetDateTime.class),
                row.getObject("arrived_at", OffsetDateTime.class));
        } catch (JsonProcessingException error) {
            throw new java.sql.SQLException("Invalid stored trip stops", error);
        }
    }

    @GetMapping("/api/admin/trips")
    List<MonitoredTrip> monitor(@AuthenticationPrincipal Jwt jwt) {
        return db.query("SELECT " + ASSIGNMENT_COLUMNS + ", fix.latitude,fix.longitude,fix.recorded_at "
            + ASSIGNMENT_FROM + """
            LEFT JOIN LATERAL (
                SELECT ST_Y(p.point) AS latitude, ST_X(p.point) AS longitude, p.recorded_at
                FROM gps_positions p
                WHERE p.device_id=t.gps_device_id AND p.recorded_at>=t.started_at
                  AND (t.arrived_at IS NULL OR p.recorded_at<=t.arrived_at)
                ORDER BY p.recorded_at DESC,p.sequence DESC LIMIT 1
            ) fix ON true
            WHERE t.organization_id=?
            ORDER BY (t.started_at IS NOT NULL AND t.arrived_at IS NULL) DESC, t.planned_start DESC
            """, (row, index) -> new MonitoredTrip(assignment(row), row.getString("driver_email"),
                row.getObject("recorded_at", OffsetDateTime.class) == null ? null :
                    new Fix(row.getDouble("latitude"), row.getDouble("longitude"),
                        row.getObject("recorded_at", OffsetDateTime.class))), jwt.getClaimAsString("org"));
    }

    @PostMapping("/api/admin/trips")
    @ResponseStatus(HttpStatus.CREATED)
    @Transactional
    Map<String,UUID> create(@AuthenticationPrincipal Jwt jwt, @RequestBody Plan plan) throws JsonProcessingException {
        if (plan.vehicleId() == null || plan.stops() == null || plan.stops().size() > 25
            || plan.plannedStart() == null || plan.plannedArrival() == null
            || !plan.plannedArrival().isAfter(plan.plannedStart())
            || (plan.instructions() != null && plan.instructions().length() > 4000)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid trip plan");
        }
        String origin = place(plan.origin());
        String destination = place(plan.destination());
        List<String> stops = plan.stops().stream().map(Trips::place).toList();
        String profile = plan.vehicleProfile();
        if (profile != null && !List.of("CAR","VAN","TRUCK").contains(profile)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid vehicle profile");
        }
        String route = routeGeometry(plan.plannedRoute());
        UUID id = UUID.randomUUID();
        String org = jwt.getClaimAsString("org");
        int inserted = db.update("""
            INSERT INTO trips (id,organization_id,vehicle_id,driver_user_id,origin,destination,stops,instructions,
                planned_start,planned_arrival,vehicle_profile,planned_route)
            SELECT ?,v.organization_id,v.id,u.id,?,?,?::jsonb,?,?,?,?,ST_GeomFromText(?,4326)
            FROM vehicles v JOIN users u ON u.organization_id=v.organization_id
            WHERE v.organization_id=? AND v.id=? AND u.id=? AND u.role='DRIVER' AND u.enabled
            FOR SHARE OF u
            """, id,origin,destination,json.writeValueAsString(stops),
            plan.instructions() == null ? "" : plan.instructions().strip(),plan.plannedStart(),
            plan.plannedArrival(),profile,route,org,plan.vehicleId(),plan.driverUserId());
        if (inserted == 0) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Vehicle or driver not found");
        tracking.audit(jwt, "create:trip:" + id);
        return Map.of("id", id);
    }

    private static String routeGeometry(List<Coordinate> points) {
        if (points == null || points.isEmpty()) return null;
        if (points.size() < 2 || points.size() > 2000) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid planned route");
        var coordinates = new java.util.StringJoiner(",", "LINESTRING(", ")");
        for (Coordinate point : points) {
            if (point == null || point.latitude() == null || point.longitude() == null
                || !(Math.abs(point.latitude()) <= 90 && Math.abs(point.longitude()) <= 180)) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid route coordinate");
            }
            coordinates.add(point.longitude() + " " + point.latitude());
        }
        return coordinates.toString();
    }

    private static String place(String text) {
        if (text == null || text.isBlank() || text.length() > 250) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid route location");
        }
        return text.strip();
    }

    @GetMapping("/api/phone/trips")
    List<Assignment> assigned(@AuthenticationPrincipal Jwt jwt) {
        return db.query("SELECT " + ASSIGNMENT_COLUMNS + ASSIGNMENT_FROM + """
            WHERE t.organization_id=? AND u.email=? AND u.role='DRIVER'
            ORDER BY (t.started_at IS NOT NULL AND t.arrived_at IS NULL) DESC,
                (t.arrived_at IS NULL) DESC,t.planned_start DESC
            """, (row, index) -> assignment(row), jwt.getClaimAsString("org"), jwt.getSubject());
    }

    @PostMapping("/api/phone/trips/{id}/start")
    void start(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID id, @RequestBody Start action) {
        if (action.browser() == null) throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        String deviceId = PhoneGps.device(jwt, action.browser());
        try {
            int updated = db.update("""
                UPDATE trips t SET started_at=COALESCE(t.started_at,now()), gps_device_id=d.id
                FROM users u,devices d
                WHERE t.id=? AND t.organization_id=? AND u.organization_id=t.organization_id
                  AND u.id=t.driver_user_id AND u.email=? AND u.role='DRIVER'
                  AND d.organization_id=t.organization_id AND d.id=? AND t.arrived_at IS NULL
                  AND (t.started_at IS NULL OR t.gps_device_id=d.id)
                """, id,jwt.getClaimAsString("org"),jwt.getSubject(),deviceId);
            if (updated == 0) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Trip or phone unavailable");
        } catch (DataIntegrityViolationException conflict) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "The driver or vehicle already has an active trip");
        }
    }

    @PostMapping("/api/phone/trips/{id}/arrive")
    void arrive(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID id) {
        int updated = db.update("""
            UPDATE trips t SET arrived_at=COALESCE(t.arrived_at,now())
            FROM users u
            WHERE t.id=? AND t.organization_id=? AND u.organization_id=t.organization_id
              AND u.id=t.driver_user_id AND u.email=? AND u.role='DRIVER' AND t.started_at IS NOT NULL
            """, id,jwt.getClaimAsString("org"),jwt.getSubject());
        if (updated == 0) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Active trip not found");
    }
}
