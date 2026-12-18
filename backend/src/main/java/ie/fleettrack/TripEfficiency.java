package ie.fleettrack;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.JsonNode;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@RestController
class TripEfficiency {
    private static final BigDecimal MAX_AMOUNT = new BigDecimal("999999.99");
    private static final BigDecimal MAX_KM = new BigDecimal("999999.999");
    private static final BigDecimal SECONDS_PER_HOUR = BigDecimal.valueOf(3600);
    private final JdbcTemplate db;
    private final Tracking tracking;

    TripEfficiency(JdbcTemplate db, Tracking tracking) {
        this.db = db;
        this.tracking = tracking;
    }

    record Inputs(BigDecimal plannedKm, BigDecimal estimatedFuelEur, BigDecimal estimatedTollsEur,
                  BigDecimal estimatedHourlyEur, BigDecimal recordedFuelEur, BigDecimal recordedTollsEur,
                  BigDecimal recordedHourlyEur) {}
    record Cost(BigDecimal fuelEur, BigDecimal tollsEur, BigDecimal hourlyEur, Long workSeconds,
                BigDecimal labourEur, BigDecimal totalEur, BigDecimal perKmEur) {}
    record Costs(Inputs inputs, Cost estimated, Cost recorded) {}
    // No structured rows means the visit summary is unavailable, not zero visits.
    record Visits(int planned, int visited, int skipped, int pending) {}
    record Report(BigDecimal plannedKm, BigDecimal measuredKm, BigDecimal reconstructedKm, boolean distancePartial,
                  long plannedSeconds, Long actualSeconds, Integer plannedStops, Integer observedStops, Visits visits,
                  int scheduleProgressPercent, @JsonInclude(JsonInclude.Include.NON_NULL) Costs costs) {}
    record Plan(String org, UUID id, long driverId, OffsetDateTime plannedStart, OffsetDateTime plannedArrival,
                OffsetDateTime started, OffsetDateTime arrived, Visits visits,
                BigDecimal routeKm, BigDecimal manualKm) {}

    @PutMapping("/api/admin/trips/{id}/efficiency")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Transactional
    void update(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID id, @RequestBody Inputs inputs) {
        Tracking.requireAdmin(jwt);
        String org = jwt.getClaimAsString("org");
        var plan = checked(inputs.plannedKm(), MAX_KM, 3);
        int changed = db.update("""
            INSERT INTO trip_efficiency_inputs (organization_id,trip_id,planned_km,estimated_fuel_eur,
                estimated_tolls_eur,estimated_hourly_eur,recorded_fuel_eur,recorded_tolls_eur,recorded_hourly_eur)
            SELECT organization_id,id,?,?,?,?,?,?,? FROM trips WHERE organization_id=? AND id=?
            ON CONFLICT(organization_id,trip_id) DO UPDATE SET planned_km=excluded.planned_km,
                estimated_fuel_eur=excluded.estimated_fuel_eur,estimated_tolls_eur=excluded.estimated_tolls_eur,
                estimated_hourly_eur=excluded.estimated_hourly_eur,recorded_fuel_eur=excluded.recorded_fuel_eur,
                recorded_tolls_eur=excluded.recorded_tolls_eur,recorded_hourly_eur=excluded.recorded_hourly_eur
            """,plan,money(inputs.estimatedFuelEur()),money(inputs.estimatedTollsEur()),money(inputs.estimatedHourlyEur()),
            money(inputs.recordedFuelEur()),money(inputs.recordedTollsEur()),money(inputs.recordedHourlyEur()),org,id);
        if (changed == 0) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        tracking.audit(jwt,"save:trip-efficiency:" + id);
    }

    Report report(Plan plan, OffsetDateTime end, List<TripHistory.Point> points,
                  List<TripHistory.Gap> gaps, int stops, boolean truncated, boolean includeCosts) {
        BigDecimal plannedKm = plan.manualKm() == null ? plan.routeKm() : plan.manualKm();
        long plannedSeconds = Duration.between(plan.plannedStart(),plan.plannedArrival()).toSeconds();
        Long actualSeconds = plan.started() == null ? null : Math.max(0,Duration.between(plan.started(),end).toSeconds());
        int progress = plan.arrived() != null ? 100 : actualSeconds == null ? 0
            : Math.min(99, (int) Math.floor(actualSeconds * 100.0 / Math.max(1,plannedSeconds)));
        double travelled = 0;
        int measuredLegs = 0;
        for (int i=1;i<points.size();i++) {
            var a = points.get(i-1);
            var b = points.get(i);
            Duration interval = Duration.between(a.time(),b.time());
            if (!interval.isPositive() || interval.compareTo(Duration.ofSeconds(TripHistory.GPS_GAP_SECONDS)) > 0
                || b.signalGap()) continue;
            measuredLegs++;
            if (a.speed() > 3 || b.speed() > 3) travelled += distance(a.latitude(),a.longitude(),b.latitude(),b.longitude());
        }
        BigDecimal measuredKm = measuredLegs == 0 ? null : km(travelled);
        BigDecimal reconstructedKm = reconstructed(gaps);
        boolean partial = plan.started() != null && (measuredKm == null || truncated || !gaps.isEmpty());
        var costs = includeCosts ? costs(plan,plannedKm,plannedSeconds,partial || measuredKm == null
            ? null : BigDecimal.valueOf(travelled)) : null;
        BigDecimal displayPlan = plannedKm == null ? null : plannedKm.setScale(3,RoundingMode.HALF_UP);
        return new Report(displayPlan,measuredKm,reconstructedKm,partial,plannedSeconds,actualSeconds,
            plan.visits() == null ? null : plan.visits().planned(),
            measuredLegs == 0 ? null : stops,plan.visits(),progress,costs);
    }

    private Costs costs(Plan plan,BigDecimal plannedKm,long plannedSeconds,BigDecimal coveredDistance) {
        Inputs values = db.query("""
            SELECT * FROM trip_efficiency_inputs WHERE organization_id=? AND trip_id=?
            """, (row,index) -> new Inputs(row.getBigDecimal("planned_km"),row.getBigDecimal("estimated_fuel_eur"),
                row.getBigDecimal("estimated_tolls_eur"),row.getBigDecimal("estimated_hourly_eur"),
                row.getBigDecimal("recorded_fuel_eur"),row.getBigDecimal("recorded_tolls_eur"),
                row.getBigDecimal("recorded_hourly_eur")),plan.org(),plan.id())
            .stream().findFirst().orElseGet(() -> new Inputs(null,null,null,null,null,null,null));
        Long actualWork = plan.arrived() == null || plan.started() == null ? null : recordedWork(plan);
        return new Costs(values,cost(values.estimatedFuelEur(),values.estimatedTollsEur(),values.estimatedHourlyEur(),
            plannedSeconds,plannedKm),cost(values.recordedFuelEur(),values.recordedTollsEur(),values.recordedHourlyEur(),
            actualWork,plan.arrived() == null ? null : coveredDistance));
    }

    private Long recordedWork(Plan plan) {
        // Merge overlapping corrected shifts before counting; do not treat unclosed shifts as final data.
        if (Boolean.TRUE.equals(db.queryForObject("""
            SELECT EXISTS (SELECT 1 FROM work_shifts
                WHERE organization_id=? AND user_id=? AND ended_at IS NULL AND started_at<?)
            """,Boolean.class,plan.org(),plan.driverId(),plan.arrived()))) return null;
        return db.queryForObject("""
            SELECT floor(sum(extract(epoch FROM upper(period)-lower(period))))::bigint
            FROM unnest((
                SELECT range_agg(tstzrange(greatest(started_at,?),least(ended_at,?),'[)'))
                FROM work_shifts WHERE organization_id=? AND user_id=? AND started_at<? AND ended_at>?
            )) AS periods(period)
            """,Long.class,plan.started(),plan.arrived(),plan.org(),plan.driverId(),plan.arrived(),plan.started());
    }

    static Cost cost(BigDecimal fuel,BigDecimal tolls,BigDecimal rate,Long workSeconds,BigDecimal kilometres) {
        BigDecimal labour = rate == null || workSeconds == null ? null :
            rate.multiply(BigDecimal.valueOf(workSeconds)).divide(SECONDS_PER_HOUR,2,RoundingMode.HALF_UP);
        BigDecimal total = fuel == null || tolls == null || labour == null ? null : fuel.add(tolls).add(labour);
        BigDecimal perKm = total == null || kilometres == null || kilometres.signum() <= 0 ? null
            : total.divide(kilometres,2,RoundingMode.HALF_UP);
        return new Cost(fuel,tolls,rate,workSeconds,labour,total,perKm);
    }

    private static BigDecimal reconstructed(List<TripHistory.Gap> gaps) {
        double travelled = 0;
        int legs = 0;
        for (var gap : gaps) {
            if (!"ESTIMATED".equals(gap.status()) || gap.positions() == null) continue;
            JsonNode path = gap.positions();
            if (!path.isArray() || path.size() < 2) continue;
            double length = 0;
            boolean usable = true;
            for (int i=1;i<path.size();i++) {
                JsonNode a = path.get(i-1), b = path.get(i);
                if (!coordinate(a) || !coordinate(b)) { usable = false; break; }
                length += distance(a.path("latitude").asDouble(),a.path("longitude").asDouble(),
                    b.path("latitude").asDouble(),b.path("longitude").asDouble());
            }
            if (usable) { travelled += length; legs += path.size()-1; }
        }
        return legs == 0 ? null : km(travelled);
    }

    private static boolean coordinate(JsonNode point) {
        var lat = point.path("latitude");
        var lon = point.path("longitude");
        return lat.isNumber() && lon.isNumber() && Math.abs(lat.asDouble()) <= 90 && Math.abs(lon.asDouble()) <= 180;
    }

    static double distance(double lat1,double lon1,double lat2,double lon2) {
        double latitude = Math.sin(Math.toRadians(lat2-lat1)/2);
        double longitude = Math.sin(Math.toRadians(lon2-lon1)/2);
        double h = latitude*latitude + Math.cos(Math.toRadians(lat1))*Math.cos(Math.toRadians(lat2))*longitude*longitude;
        return 2 * 6371.0088 * Math.asin(Math.sqrt(Math.clamp(h,0,1)));
    }

    private static BigDecimal km(double value) { return BigDecimal.valueOf(value).setScale(3,RoundingMode.HALF_UP); }
    private static BigDecimal money(BigDecimal value) { return checked(value,MAX_AMOUNT,2); }
    private static BigDecimal checked(BigDecimal value,BigDecimal max,int scale) {
        if (value == null) return null;
        if (value.signum() < 0 || value.compareTo(max) > 0 || value.stripTrailingZeros().scale() > scale) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"Use nonnegative amounts in range and the displayed precision");
        }
        return value.setScale(scale,RoundingMode.UNNECESSARY);
    }
}
