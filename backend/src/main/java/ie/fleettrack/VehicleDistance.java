package ie.fleettrack;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.*;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/** Comparable, explicitly observed GPS distance. Never extrapolate gaps or estimate odometer mileage. */
@Component
class VehicleDistance {
    static final ZoneId ZONE = ZoneId.of("Europe/Dublin");
    private final JdbcTemplate db;
    VehicleDistance(JdbcTemplate db) { this.db=db; }

    enum Period { DAY, WEEK, MONTH }
    record Window(OffsetDateTime from,OffsetDateTime to) {}
    record Windows(Window current,Window previous) {}
    record Reading(Window window,BigDecimal observedKm,long classifiedIntervals,long observedSeconds,long skippedIntervals,boolean containsSimulated) {}
    record Comparison(Period period,Reading current,Reading previous,BigDecimal changeKm,BigDecimal changePercent) {}
    record Statistics(String timeZone,OffsetDateTime asOf,List<Comparison> comparisons) {}

    static Windows windows(Period period,ZonedDateTime now) {
        now=now.withZoneSameInstant(ZONE);
        LocalDate date=now.toLocalDate();
        LocalDate start=switch(period) {
            case DAY -> date;
            case WEEK -> date.minusDays(date.getDayOfWeek().getValue()-1L);
            case MONTH -> date.withDayOfMonth(1);
        };
        LocalDate previous=switch(period) {
            case DAY -> start.minusDays(1);
            case WEEK -> start.minusWeeks(1);
            case MONTH -> start.minusMonths(1);
        };
        // Same local wall-clock progress; cap a shorter previous calendar month, respect DST.
        LocalDateTime previousEnd=previous.atStartOfDay().plus(Duration.between(start.atStartOfDay(),now.toLocalDateTime()));
        if (previousEnd.isAfter(start.atStartOfDay())) previousEnd=start.atStartOfDay();
        return new Windows(new Window(start.atStartOfDay(ZONE).toOffsetDateTime(),now.toOffsetDateTime()),
            new Window(previous.atStartOfDay(ZONE).toOffsetDateTime(),previousEnd.atZone(ZONE).toOffsetDateTime()));
    }

    Statistics statistics(String org,String vehicle,ZonedDateTime now) {
        return new Statistics(ZONE.getId(),now.toOffsetDateTime(),
            List.of(compare(Period.DAY,org,vehicle,now),compare(Period.WEEK,org,vehicle,now),compare(Period.MONTH,org,vehicle,now)));
    }

    private Comparison compare(Period period,String org,String vehicle,ZonedDateTime now) {
        var ranges=windows(period,now);
        Reading current=read(org,vehicle,ranges.current());
        Reading previous=read(org,vehicle,ranges.previous());
        BigDecimal delta=current.observedKm()==null||previous.observedKm()==null?null:current.observedKm().subtract(previous.observedKm());
        BigDecimal percent=delta==null||previous.observedKm().signum()==0?null:
            delta.multiply(BigDecimal.valueOf(100)).divide(previous.observedKm(),1,RoundingMode.HALF_UP);
        return new Comparison(period,current,previous,delta,percent);
    }

    private Reading read(String org,String vehicle,Window window) {
        // Use the time-scoped association view (including the standalone device fallback), not today's assignment.
        // Order fixes across ALL attributed devices, rejecting a switch or overlapping observation at the same instant.
        // Only classify intervals entirely inside the window; short boundary losses are not extrapolated.
        Map<String,Object> value=db.queryForMap("""
            WITH attributed AS (
                SELECT p.device_id,p.recorded_at,p.sequence,p.event_id,p.point,a.period,
                    CASE WHEN coalesce(p.speed_measured,p.speed_kmh<>0 OR p.device_id NOT LIKE 'phone-%')
                        THEN p.speed_kmh END AS speed,
                    count(*) OVER (PARTITION BY p.recorded_at) AS at_time
                FROM vehicle_device_periods a JOIN gps_positions p ON p.device_id=a.device_id AND a.period @> p.recorded_at
                WHERE a.organization_id=? AND a.vehicle_id=?
                  AND a.period && tstzrange(?::timestamptz,?::timestamptz,'[)')
                  AND p.recorded_at>=? AND p.recorded_at<?
            ), consecutive AS (
                SELECT *,lag(device_id) OVER w AS prior_device,lag(period) OVER w AS prior_period,
                    lag(recorded_at) OVER w AS prior_time,lag(point) OVER w AS prior_point,
                    lag(speed) OVER w AS prior_speed,lag(at_time) OVER w AS prior_at_time
                FROM attributed WINDOW w AS (ORDER BY recorded_at,device_id,sequence,event_id)
            ), classified AS (
                SELECT *, CASE WHEN prior_device=device_id AND prior_period=period
                    AND at_time=1 AND prior_at_time=1
                    AND recorded_at>prior_time AND recorded_at-prior_time<=make_interval(secs=>?)
                    AND speed IS NOT NULL AND prior_speed IS NOT NULL
                    AND NOT EXISTS (SELECT 1 FROM signal_events s WHERE s.device_id=consecutive.device_id
                        AND s.gps_status='LOST' AND s.recorded_at>consecutive.prior_time AND s.recorded_at<consecutive.recorded_at)
                    THEN CASE WHEN speed<=3 AND prior_speed<=3 THEN 0
                        ELSE ST_Distance(prior_point::geography,point::geography)/1000 END END AS km
                FROM consecutive WHERE prior_time IS NOT NULL
            )
            SELECT round(sum(km)::numeric,3) AS km,count(km) AS intervals,
                coalesce(floor(sum(extract(epoch FROM recorded_at-prior_time)) FILTER (WHERE km IS NOT NULL)),0)::bigint AS seconds,
                count(*) FILTER(WHERE km IS NULL) AS skipped,
                coalesce(bool_or(device_id ~ '^sim-[0-9]{3}$') FILTER (WHERE km IS NOT NULL),false) AS simulated
            FROM classified
            """,org,vehicle,window.from(),window.to(),window.from(),window.to(),TripHistory.GPS_GAP_SECONDS);
        return new Reading(window,(BigDecimal)value.get("km"),((Number)value.get("intervals")).longValue(),
            ((Number)value.get("seconds")).longValue(),((Number)value.get("skipped")).longValue(),Boolean.TRUE.equals(value.get("simulated")));
    }
}
