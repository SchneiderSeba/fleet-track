package ie.fleettrack;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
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

    private final PhoneGps phoneGps;

    Trips(JdbcTemplate db, ObjectMapper json, PhoneGps phoneGps) {
        this.db = db;
        this.json = json;
        this.phoneGps = phoneGps;
    }

    record Plan(String vehicleId, long driverUserId, String origin, String destination, List<String> stops,
                String instructions, OffsetDateTime plannedStart, OffsetDateTime plannedArrival,
                String vehicleProfile, List<Coordinate> plannedRoute) {}
    record Coordinate(Double latitude, Double longitude) {}
    record Start(UUID browser) {}
    record Assignment(UUID id, String vehicleName, String origin, String destination,
        List<String> stops, String instructions, OffsetDateTime plannedStart, OffsetDateTime plannedArrival,
        OffsetDateTime estimatedArrival, OffsetDateTime startedAt, OffsetDateTime arrivedAt, OffsetDateTime cancelledAt) {}
    record Fix(double latitude, double longitude, OffsetDateTime recordedAt) {}
    record MonitoredTrip(Assignment assignment, long driverUserId, String driverEmail, Fix lastFix, int version) {}
    record Edit(Integer version, Plan plan) {}
    record Cancel(Integer version) {}
    record PlanForEdit(int version, Plan plan) {}
    record Change(long id, String actor, OffsetDateTime changedAt, String action, JsonNode previous, JsonNode current) {}
    private record PreparedPlan(String origin, String destination, String stops, String instructions, String route) {}
    private record TripState(int version, boolean started, boolean cancelled) {}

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
                row.getObject("arrived_at", OffsetDateTime.class), row.getObject("cancelled_at", OffsetDateTime.class));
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
            """, (row, index) -> new MonitoredTrip(assignment(row), row.getLong("driver_user_id"), row.getString("driver_email"),
                row.getObject("recorded_at", OffsetDateTime.class) == null ? null :
                    new Fix(row.getDouble("latitude"), row.getDouble("longitude"),
                        row.getObject("recorded_at", OffsetDateTime.class)), row.getInt("dispatch_version")), jwt.getClaimAsString("org"));
    }

    @PostMapping("/api/admin/trips")
    @ResponseStatus(HttpStatus.CREATED)
    @Transactional
    Map<String,UUID> create(@AuthenticationPrincipal Jwt jwt, @RequestBody Plan plan) throws JsonProcessingException {
        var prepared = prepare(plan);
        String org = lockSchedule(jwt);
        UUID id = UUID.randomUUID();
        validateResources(org, plan);
        rejectOverlap(org, id, plan);
        db.update("""
            INSERT INTO trips (id,organization_id,vehicle_id,driver_user_id,origin,destination,stops,instructions,
                planned_start,planned_arrival,vehicle_profile,planned_route)
            VALUES (?,?,?,?,?,?,?::jsonb,?,?,?,?,ST_GeomFromText(?,4326))
            """, id,org,plan.vehicleId(),plan.driverUserId(),prepared.origin(),prepared.destination(),prepared.stops(),
            prepared.instructions(),plan.plannedStart(),plan.plannedArrival(),plan.vehicleProfile(),prepared.route());
        audit(jwt, id, "CREATED", null);
        return Map.of("id", id);
    }

    @GetMapping("/api/admin/trips/{id}/plan")
    PlanForEdit plan(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID id) {
        var plans = db.query("""
            SELECT trips.*, ST_AsGeoJSON(planned_route,15) AS route
            FROM trips WHERE organization_id=? AND id=?
            """, (row, index) -> {
                if (row.getObject("started_at") != null || row.getObject("cancelled_at") != null) {
                    throw conflict("Only scheduled trips can be edited.");
                }
                try {
                    var route = new java.util.ArrayList<Coordinate>();
                    if (row.getString("route") != null) {
                        for (var point : json.readTree(row.getString("route")).path("coordinates")) {
                            route.add(new Coordinate(point.get(1).asDouble(),point.get(0).asDouble()));
                        }
                    }
                    return new PlanForEdit(row.getInt("dispatch_version"),
                        new Plan(row.getString("vehicle_id"),row.getLong("driver_user_id"),
                            row.getString("origin"),row.getString("destination"),
                            List.of(json.readValue(row.getString("stops"), String[].class)),row.getString("instructions"),
                            row.getObject("planned_start",OffsetDateTime.class),row.getObject("planned_arrival",OffsetDateTime.class),
                            row.getString("vehicle_profile"),route));
                } catch (JsonProcessingException error) {
                    throw new java.sql.SQLException("Invalid stored trip plan", error);
                }
            }, jwt.getClaimAsString("org"), id);
        return plans.stream().findFirst().orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
    }

    @PutMapping("/api/admin/trips/{id}/plan")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Transactional
    void edit(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID id, @RequestBody Edit change) throws JsonProcessingException {
        Plan plan = change.plan();
        var prepared = prepare(plan);
        String org = lockSchedule(jwt);
        requireScheduled(org, id, change.version());
        validateResources(org, plan);
        rejectOverlap(org, id, plan);
        String before = snapshot(org, id);
        db.update("""
            UPDATE trips SET vehicle_id=?,driver_user_id=?,origin=?,destination=?,stops=?::jsonb,instructions=?,
                planned_start=?,planned_arrival=?,vehicle_profile=?,planned_route=ST_GeomFromText(?,4326),
                dispatch_version=dispatch_version+1
            WHERE organization_id=? AND id=?
            """, plan.vehicleId(),plan.driverUserId(),prepared.origin(),prepared.destination(),prepared.stops(),
            prepared.instructions(),plan.plannedStart(),plan.plannedArrival(),plan.vehicleProfile(),prepared.route(),org,id);
        audit(jwt, id, "UPDATED", before);
    }

    @PostMapping("/api/admin/trips/{id}/cancel")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Transactional
    void cancel(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID id, @RequestBody Cancel change) {
        String org = lockSchedule(jwt);
        requireScheduled(org, id, change.version());
        String before = snapshot(org, id);
        db.update("UPDATE trips SET cancelled_at=clock_timestamp(),dispatch_version=dispatch_version+1 WHERE organization_id=? AND id=?",
            org,id);
        audit(jwt, id, "CANCELLED", before);
    }

    @GetMapping("/api/admin/trips/{id}/changes")
    List<Change> changes(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID id) {
        String org = jwt.getClaimAsString("org");
        if (!Boolean.TRUE.equals(db.queryForObject("SELECT EXISTS (SELECT 1 FROM trips WHERE organization_id=? AND id=?)",
            Boolean.class,org,id))) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        return db.query("""
            SELECT id,actor,changed_at,action,previous,current FROM trip_dispatch_changes
            WHERE organization_id=? AND trip_id=? ORDER BY id DESC
            """, (row,index) -> {
                try {
                    return new Change(row.getLong("id"),row.getString("actor"),row.getObject("changed_at",OffsetDateTime.class),
                        row.getString("action"),row.getString("previous") == null ? null : json.readTree(row.getString("previous")),
                        json.readTree(row.getString("current")));
                } catch (JsonProcessingException error) {
                    throw new java.sql.SQLException("Invalid trip audit snapshot",error);
                }
            }, org,id);
    }

    // All dispatch writes and starts lock the same organization row before inspecting trip state.
    // The following SELECT sees the winner's committed schedule even across different API replicas.
    private String lockSchedule(Jwt jwt) {
        String org = jwt.getClaimAsString("org");
        if (db.queryForList("SELECT id FROM organizations WHERE id=? FOR NO KEY UPDATE",String.class,org).isEmpty()) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        }
        return org;
    }

    private void requireScheduled(String org, UUID id, Integer version) {
        if (version == null || version < 0) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Trip version is required.");
        var state = db.query("""
            SELECT dispatch_version,started_at IS NOT NULL AS started,cancelled_at IS NOT NULL AS cancelled
            FROM trips WHERE organization_id=? AND id=? FOR UPDATE
            """, (row,index) -> new TripState(row.getInt(1),row.getBoolean(2),row.getBoolean(3)),org,id)
            .stream().findFirst().orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
        if (state.started() || state.cancelled()) throw conflict("Only scheduled trips can be changed or cancelled.");
        if (state.version() != version) throw conflict("Another dispatcher changed this trip. Reload it before saving.");
    }

    private void validateResources(String org, Plan plan) {
        if (db.queryForList("""
            SELECT v.id FROM vehicles v JOIN users u ON u.organization_id=v.organization_id
            WHERE v.organization_id=? AND v.id=? AND u.id=? AND u.role='DRIVER' AND u.enabled
            FOR SHARE OF v,u
            """, String.class,org,plan.vehicleId(),plan.driverUserId()).isEmpty()) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Vehicle or enabled driver not found in this organization.");
        }
    }

    private void rejectOverlap(String org, UUID id, Plan plan) {
        boolean driver = false, vehicle = false;
        for (var match : db.query("""
            SELECT driver_user_id=? AS driver_conflict,vehicle_id=? AS vehicle_conflict FROM trips
            WHERE organization_id=? AND id<>? AND cancelled_at IS NULL AND arrived_at IS NULL
              AND (driver_user_id=? OR vehicle_id=?) AND planned_start<? AND planned_arrival>?
            """, (row,index) -> new boolean[] {row.getBoolean(1),row.getBoolean(2)}, plan.driverUserId(),plan.vehicleId(),
            org,id,plan.driverUserId(),plan.vehicleId(),plan.plannedArrival(),plan.plannedStart())) {
            driver |= match[0];
            vehicle |= match[1];
        }
        if (driver || vehicle) {
            String resource = driver && vehicle ? "driver and vehicle already have" :
                driver ? "driver already has" : "vehicle already has";
            throw conflict("The " + resource + " an overlapping trip. Choose another time or assignment.");
        }
    }

    private static ResponseStatusException conflict(String reason) {
        return new ResponseStatusException(HttpStatus.CONFLICT, reason);
    }

    private String snapshot(String org, UUID id) {
        return db.queryForObject("""
            SELECT ((to_jsonb(t) - ARRAY['id','organization_id','gps_device_id','started_at','arrived_at','dispatch_version'])
                || jsonb_build_object('planned_route',ST_AsGeoJSON(t.planned_route,15)::jsonb))::text
            FROM trips t WHERE organization_id=? AND id=?
            """, String.class,org,id);
    }

    private void audit(Jwt jwt, UUID id, String action, String before) {
        String org = jwt.getClaimAsString("org");
        db.update("""
            INSERT INTO trip_dispatch_changes(organization_id,trip_id,actor,action,previous,current)
            VALUES (?,?,?,?,?::jsonb,?::jsonb)
            """,org,id,jwt.getSubject(),action,before,snapshot(org,id));
        db.update("INSERT INTO audit_logs(organization_id,actor,action) VALUES (?,?,?)",
            org,jwt.getSubject(),switch (action) {
                case "CREATED" -> "create:trip:" + id;
                case "CANCELLED" -> "cancel:trip:" + id;
                default -> "edit:trip:" + id;
            });
    }

    private PreparedPlan prepare(Plan plan) throws JsonProcessingException {
        if (plan == null || plan.vehicleId() == null || plan.driverUserId() <= 0 || plan.stops() == null || plan.stops().size() > 25
            || plan.plannedStart() == null || plan.plannedArrival() == null
            || !plan.plannedArrival().isAfter(plan.plannedStart())
            || (plan.instructions() != null && plan.instructions().length() > 4000)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid trip plan");
        }
        if (plan.vehicleProfile() != null && !List.of("CAR","VAN","TRUCK").contains(plan.vehicleProfile())) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid vehicle profile");
        }
        return new PreparedPlan(place(plan.origin()),place(plan.destination()),
            json.writeValueAsString(plan.stops().stream().map(Trips::place).toList()),
            plan.instructions() == null ? "" : plan.instructions().strip(), routeGeometry(plan.plannedRoute()));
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
                (t.arrived_at IS NULL AND t.cancelled_at IS NULL) DESC,t.planned_start DESC
            """, (row, index) -> assignment(row), jwt.getClaimAsString("org"), jwt.getSubject());
    }

    @PostMapping("/api/phone/trips/{id}/start")
    @Transactional
    void start(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID id, @RequestBody Start action) {
        if (action.browser() == null) throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        String org = lockSchedule(jwt);
        String deviceId = phoneGps.requireOwnDevice(jwt,action.browser());
        try {
            int updated = db.update("""
                UPDATE trips t SET started_at=COALESCE(t.started_at,now()), gps_device_id=d.id
                FROM users u,devices d
                WHERE t.id=? AND t.organization_id=? AND u.organization_id=t.organization_id
                  AND u.id=t.driver_user_id AND u.email=? AND u.role='DRIVER'
                  AND d.organization_id=t.organization_id AND d.id=? AND t.arrived_at IS NULL AND t.cancelled_at IS NULL
                  AND (t.started_at IS NULL OR t.gps_device_id=d.id)
                """, id,org,jwt.getSubject(),deviceId);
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
