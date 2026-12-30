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
    private final DispatchCompliance compliance;

    Trips(JdbcTemplate db, ObjectMapper json, PhoneGps phoneGps, DispatchCompliance compliance) {
        this.db = db;
        this.json = json;
        this.phoneGps = phoneGps;
        this.compliance = compliance;
    }

    record Plan(String vehicleId, long driverUserId, String origin, String destination, List<String> stops,
                String instructions, OffsetDateTime plannedStart, OffsetDateTime plannedArrival,
                String vehicleProfile, List<Coordinate> plannedRoute, String complianceAcknowledgement) {}
    record Coordinate(Double latitude, Double longitude) {}
    record Start(UUID browser) {}
    record Assignment(UUID id, String vehicleName, String origin, String destination,
        List<String> stops, String instructions, OffsetDateTime plannedStart, OffsetDateTime plannedArrival,
        OffsetDateTime estimatedArrival, OffsetDateTime startedAt, OffsetDateTime arrivedAt, OffsetDateTime cancelledAt,
        OffsetDateTime interruptedAt, String interruptionReason) {}
    record Fix(double latitude, double longitude, OffsetDateTime recordedAt) {}
    record MonitoredTrip(Assignment assignment, long driverUserId, String driverEmail, Fix lastFix, int version) {}
    record Edit(Integer version, Plan plan) {}
    record Cancel(Integer version) {}
    record Interrupt(Integer version, String reason) {}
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
                row.getObject("arrived_at", OffsetDateTime.class), row.getObject("cancelled_at", OffsetDateTime.class),
                row.getObject("interrupted_at", OffsetDateTime.class), row.getString("interruption_reason"));
        } catch (JsonProcessingException error) {
            throw new java.sql.SQLException("Invalid stored trip stops", error);
        }
    }

    record Cursor(OffsetDateTime plannedStart, UUID id) {}
    record Page<T>(List<T> items, Cursor next) {}

    private static final String ACTIVE = "t.started_at IS NOT NULL AND t.arrived_at IS NULL AND t.cancelled_at IS NULL AND t.interrupted_at IS NULL";
    private static final String LAST_FIX = """
            LEFT JOIN LATERAL (
                SELECT ST_Y(p.point) AS latitude, ST_X(p.point) AS longitude, p.recorded_at
                FROM gps_positions p
                WHERE p.device_id=t.gps_device_id AND p.recorded_at>=t.started_at
                  AND (coalesce(t.arrived_at,t.interrupted_at) IS NULL OR p.recorded_at<=coalesce(t.arrived_at,t.interrupted_at))
                ORDER BY p.recorded_at DESC,p.sequence DESC LIMIT 1
            ) fix ON true
            """;

    private MonitoredTrip monitored(java.sql.ResultSet row, int index) throws java.sql.SQLException {
        var stamp=row.getObject("recorded_at",OffsetDateTime.class);
        return new MonitoredTrip(assignment(row),row.getLong("driver_user_id"),row.getString("driver_email"),
            stamp == null ? null : new Fix(row.getDouble("latitude"),row.getDouble("longitude"),stamp),
            row.getInt("dispatch_version"));
    }

    private static final String MONITOR_COLUMNS = "SELECT " + ASSIGNMENT_COLUMNS +
        ", fix.latitude,fix.longitude,fix.recorded_at " + ASSIGNMENT_FROM + LAST_FIX;

    @GetMapping("/api/admin/trips")
    List<MonitoredTrip> monitor(@AuthenticationPrincipal Jwt jwt) {
        return db.query(MONITOR_COLUMNS + " WHERE t.organization_id=? ORDER BY (" + ACTIVE +
            ") DESC,t.planned_start DESC,t.id DESC",this::monitored,jwt.getClaimAsString("org"));
    }

    @GetMapping("/api/admin/trips/{id}")
    MonitoredTrip monitoredTrip(@AuthenticationPrincipal Jwt jwt,@PathVariable UUID id) {
        return db.query(MONITOR_COLUMNS+" WHERE t.organization_id=? AND t.id=?",this::monitored,
            jwt.getClaimAsString("org"),id).stream().findFirst().orElseThrow(()->new ResponseStatusException(HttpStatus.NOT_FOUND));
    }

    private record Filter(String where,List<Object> args) {}
    private Filter adminFilter(Jwt jwt, Long driver, OffsetDateTime from, OffsetDateTime to, String status) {
        if ((from==null)!=(to==null) || (from!=null && !to.isAfter(from)))
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"Provide a valid date window");
        var where=new StringBuilder(" WHERE t.organization_id=?");
        var args=new java.util.ArrayList<Object>();
        args.add(jwt.getClaimAsString("org"));
        if (driver!=null) {
            where.append(" AND t.driver_user_id=?");
            args.add(driver);
        }
        if (from!=null) {
            where.append(" AND t.planned_start<? AND t.planned_arrival>?");
            args.add(to); args.add(from);
        }
        if (status!=null) where.append(switch(status) {
            case "Scheduled" -> " AND t.started_at IS NULL AND t.arrived_at IS NULL AND t.cancelled_at IS NULL AND t.interrupted_at IS NULL";
            case "In progress" -> " AND ("+ACTIVE+")";
            case "Arrived" -> " AND t.arrived_at IS NOT NULL AND t.cancelled_at IS NULL";
            case "Cancelled" -> " AND t.cancelled_at IS NOT NULL";
            case "Interrupted" -> " AND t.interrupted_at IS NOT NULL";
            default -> throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"Unknown trip status");
        });
        return new Filter(where.toString(),args);
    }

    record DriverOption(long id,String name,String email) {}
    @GetMapping("/api/admin/trips/drivers")
    List<DriverOption> historicalDrivers(@AuthenticationPrincipal Jwt jwt) {
        return db.query("""
            SELECT u.id,u.name,u.email FROM users u WHERE u.organization_id=?
              AND (u.role='DRIVER' OR EXISTS (
                SELECT 1 FROM trips t WHERE t.organization_id=u.organization_id AND t.driver_user_id=u.id))
            ORDER BY coalesce(u.name,u.email),u.id
            """,(row,index)->new DriverOption(row.getLong(1),row.getString(2),row.getString(3)),jwt.getClaimAsString("org"));
    }

    @GetMapping("/api/admin/trips/active")
    List<MonitoredTrip> active(@AuthenticationPrincipal Jwt jwt,@RequestParam(required=false) Long driver,
        @RequestParam(required=false) OffsetDateTime from,@RequestParam(required=false) OffsetDateTime to,
        @RequestParam(required=false) String status) {
        var filter=adminFilter(jwt,driver,from,to,status);
        // Active trips are pinned without a GPS lookup per row. Only the selected trip requests its latest fix.
        return db.query("SELECT "+ASSIGNMENT_COLUMNS+ASSIGNMENT_FROM+filter.where()+" AND ("+ACTIVE+
            ") ORDER BY t.planned_start DESC,t.id DESC",(row,index)->new MonitoredTrip(
                assignment(row),row.getLong("driver_user_id"),row.getString("driver_email"),null,row.getInt("dispatch_version")),
            filter.args().toArray());
    }

    @GetMapping("/api/admin/trips/page")
    Page<MonitoredTrip> monitoredPage(@AuthenticationPrincipal Jwt jwt,@RequestParam(required=false) Long driver,
        @RequestParam(required=false) OffsetDateTime from,@RequestParam(required=false) OffsetDateTime to,
        @RequestParam(required=false) String status,@RequestParam(defaultValue="25") int limit,
        @RequestParam(required=false) OffsetDateTime before,@RequestParam(required=false) UUID beforeId) {
        var filter=adminFilter(jwt,driver,from,to,status);
        var query=pageFilter(filter,before,beforeId,limit);
        var values=db.query("SELECT "+ASSIGNMENT_COLUMNS+ASSIGNMENT_FROM+query.where(),(row,index)->new MonitoredTrip(
            assignment(row),row.getLong("driver_user_id"),row.getString("driver_email"),null,row.getInt("dispatch_version")),
            query.args().toArray());
        return page(values,limit,MonitoredTrip::assignment);
    }

    private static Filter pageFilter(Filter filter,OffsetDateTime before,UUID beforeId,int limit) {
        if (limit<1 || limit>100 || (before==null)!=(beforeId==null))
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"Invalid trip page");
        var args=new java.util.ArrayList<>(filter.args());
        String where=filter.where()+" AND NOT ("+ACTIVE+")";
        if (before!=null) {
            where+=" AND (t.planned_start,t.id)<(?,?)";
            args.add(before); args.add(beforeId);
        }
        args.add(limit+1);
        return new Filter(where+" ORDER BY t.planned_start DESC,t.id DESC LIMIT ?",args);
    }

    private static <T> Page<T> page(List<T> values,int limit,java.util.function.Function<T,Assignment> lookup) {
        if(values.size()<=limit) return new Page<>(values,null);
        var items=values.subList(0,limit);
        var last=lookup.apply(items.getLast());
        return new Page<>(items,new Cursor(last.plannedStart(),last.id()));
    }

    @PostMapping("/api/admin/trips")
    @ResponseStatus(HttpStatus.CREATED)
    @Transactional
    Map<String,UUID> create(@AuthenticationPrincipal Jwt jwt, @RequestBody Plan plan) throws JsonProcessingException {
        var prepared = prepare(plan);
        String org = lockSchedule(jwt);
        UUID id = UUID.randomUUID();
        validateResources(org, plan);
        compliance.enforce(org,plan);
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

    @PostMapping("/api/admin/trips/compliance")
    @Transactional
    DispatchCompliance.Result inspectCompliance(@AuthenticationPrincipal Jwt jwt,@RequestBody Plan plan) throws JsonProcessingException {
        prepare(plan);
        String org=lockSchedule(jwt);
        validateResources(org,plan);
        return compliance.inspect(org,plan);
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
                            row.getString("vehicle_profile"),route,null));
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
        compliance.enforce(org,plan);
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

    @PostMapping("/api/admin/trips/{id}/interrupt")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Transactional
    void interrupt(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID id, @RequestBody Interrupt change) {
        String reason=change.reason()==null?"":change.reason().strip();
        if (change.version()==null || change.version()<0 || reason.isBlank() || reason.length()>500)
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"Provide the trip version and an interruption reason (1–500 characters).");
        long actor=((Number)jwt.getClaims().get("uid")).longValue();
        String org=lockSchedule(jwt);
        record State(int version, boolean active, boolean interrupted, String reason, Long actor) {}
        var state=db.query("""
            SELECT dispatch_version,started_at IS NOT NULL AND arrived_at IS NULL AND cancelled_at IS NULL AND interrupted_at IS NULL,
                interrupted_at IS NOT NULL,interruption_reason,interruption_actor_id
            FROM trips WHERE organization_id=? AND id=? FOR UPDATE
            """,(r,i)->new State(r.getInt(1),r.getBoolean(2),r.getBoolean(3),r.getString(4),r.getObject(5,Long.class)),org,id)
            .stream().findFirst().orElseThrow(()->new ResponseStatusException(HttpStatus.NOT_FOUND));
        if (state.interrupted() && state.version()==(long)change.version()+1
                && java.util.Objects.equals(state.actor(),actor) && reason.equals(state.reason())) return;
        if (!state.active() || state.version()!=change.version())
            throw conflict("Only the current version of an active trip can be interrupted. Reload before continuing.");
        String before=snapshot(org,id);
        // Keep pending stops and equipment custody unchanged; these require their own physical evidence.
        // The shared trip lock serializes driver arrival and stop resolution with interruption.
        db.update("""
            UPDATE trips SET interrupted_at=clock_timestamp(),interruption_reason=?,interruption_actor_id=?,
                dispatch_version=dispatch_version+1 WHERE organization_id=? AND id=?
            """,reason,actor,org,id);
        audit(jwt,id,"INTERRUPTED",before);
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
            WHERE organization_id=? AND id<>? AND cancelled_at IS NULL AND arrived_at IS NULL AND interrupted_at IS NULL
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
                case "INTERRUPTED" -> "interrupt:trip:" + id;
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
            ORDER BY (t.started_at IS NOT NULL AND t.arrived_at IS NULL AND t.interrupted_at IS NULL) DESC,
                (t.arrived_at IS NULL AND t.cancelled_at IS NULL AND t.interrupted_at IS NULL) DESC,t.planned_start DESC
            """, (row, index) -> assignment(row), jwt.getClaimAsString("org"), jwt.getSubject());
    }

    private static final String DRIVER_FILTER = " WHERE t.organization_id=? AND u.email=? AND u.role='DRIVER'";

    @GetMapping("/api/phone/trips/{id}")
    Assignment assignedTrip(@AuthenticationPrincipal Jwt jwt,@PathVariable UUID id) {
        return db.query("SELECT "+ASSIGNMENT_COLUMNS+ASSIGNMENT_FROM+DRIVER_FILTER+" AND t.id=?",
            (row,index)->assignment(row),jwt.getClaimAsString("org"),jwt.getSubject(),id).stream().findFirst()
            .orElseThrow(()->new ResponseStatusException(HttpStatus.NOT_FOUND));
    }

    @GetMapping("/api/phone/trips/active")
    List<Assignment> assignedActive(@AuthenticationPrincipal Jwt jwt) {
        return db.query("SELECT "+ASSIGNMENT_COLUMNS+ASSIGNMENT_FROM+DRIVER_FILTER+" AND ("+ACTIVE+")",
            (row,index)->assignment(row),jwt.getClaimAsString("org"),jwt.getSubject());
    }

    @GetMapping("/api/phone/trips/page")
    Page<Assignment> assignedPage(@AuthenticationPrincipal Jwt jwt,@RequestParam(defaultValue="25") int limit,
        @RequestParam(required=false) OffsetDateTime before,@RequestParam(required=false) UUID beforeId) {
        var filter=pageFilter(new Filter(DRIVER_FILTER,List.of(jwt.getClaimAsString("org"),jwt.getSubject())),before,beforeId,limit);
        var values=db.query("SELECT "+ASSIGNMENT_COLUMNS+ASSIGNMENT_FROM+filter.where(),(row,index)->assignment(row),
            filter.args().toArray());
        return page(values,limit,java.util.function.Function.identity());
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
                  AND d.organization_id=t.organization_id AND d.id=? AND t.arrived_at IS NULL AND t.cancelled_at IS NULL AND t.interrupted_at IS NULL
                  AND (t.started_at IS NULL OR t.gps_device_id=d.id)
                """, id,org,jwt.getSubject(),deviceId);
            if (updated == 0) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Trip or phone unavailable");
        } catch (DataIntegrityViolationException conflict) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "The driver or vehicle already has an active trip");
        }
    }

    @PostMapping("/api/phone/trips/{id}/arrive")
    @Transactional
    void arrive(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID id) {
        // Use the same trip row lock as stop resolution. Check stops only after acquiring
        // the lock so a concurrent visit/skip cannot race the arrival transaction.
        String org=jwt.getClaimAsString("org");
        Boolean arrived=db.query("""
            SELECT t.arrived_at IS NOT NULL FROM trips t JOIN users u
              ON u.id=t.driver_user_id AND u.organization_id=t.organization_id
            WHERE t.id=? AND t.organization_id=? AND u.email=? AND u.role='DRIVER'
              AND t.started_at IS NOT NULL AND t.cancelled_at IS NULL AND t.interrupted_at IS NULL
            FOR UPDATE OF t
            """,(r,i)->r.getBoolean(1),id,org,jwt.getSubject()).stream().findFirst()
            .orElseThrow(()->new ResponseStatusException(HttpStatus.NOT_FOUND,"Active trip not found"));
        // A retry never changes an arrival timestamp, including historical incomplete trips.
        if (arrived) return;
        int pending=db.queryForObject("SELECT count(*) FROM trip_stops WHERE trip_id=? AND outcome IS NULL",
            Integer.class,id);
        if (pending>0) throw new ResponseStatusException(HttpStatus.CONFLICT,
            "Resolve every located stop before marking arrival ("+pending+" pending). Confirm a visit or skip with a reason.");
        db.update("UPDATE trips SET arrived_at=now() WHERE id=? AND organization_id=?",id,org);
    }
}
