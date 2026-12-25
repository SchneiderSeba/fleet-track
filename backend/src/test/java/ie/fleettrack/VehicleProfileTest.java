package ie.fleettrack;

import java.math.BigDecimal;
import java.time.*;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class VehicleProfileTest {
    private static final ZoneId DUBLIN=ZoneId.of("Europe/Dublin");

    @Test void previousDayUsesLocalClockAcrossSpringChange() {
        var now=ZonedDateTime.of(2026,3,29,12,30,0,0,DUBLIN);
        var w=VehicleDistance.windows(VehicleDistance.Period.DAY,now);
        assertEquals(OffsetDateTime.parse("2026-03-29T00:00:00Z"),w.current().from());
        assertEquals(OffsetDateTime.parse("2026-03-29T12:30:00+01:00"),w.current().to());
        assertEquals(OffsetDateTime.parse("2026-03-28T12:30:00Z"),w.previous().to());
    }
    @Test void weekStartsMondayAndMatchesWallTimeAcrossAutumnChange() {
        var now=ZonedDateTime.of(2026,10,26,10,15,0,0,DUBLIN);
        var w=VehicleDistance.windows(VehicleDistance.Period.WEEK,now);
        assertEquals(OffsetDateTime.parse("2026-10-26T00:00:00Z"),w.current().from());
        assertEquals(OffsetDateTime.parse("2026-10-19T00:00:00+01:00"),w.previous().from());
        assertEquals(OffsetDateTime.parse("2026-10-19T10:15:00+01:00"),w.previous().to());
    }
    @Test void previousShortMonthIsCappedAndBeginningIsEmpty() {
        var now=ZonedDateTime.of(2026,3,31,9,0,0,0,DUBLIN);
        var w=VehicleDistance.windows(VehicleDistance.Period.MONTH,now);
        assertEquals(OffsetDateTime.parse("2026-02-01T00:00:00Z"),w.previous().from());
        assertEquals(OffsetDateTime.parse("2026-03-01T00:00:00Z"),w.previous().to());
        var first=VehicleDistance.windows(VehicleDistance.Period.MONTH,now.withDayOfMonth(1).toLocalDate().atStartOfDay(DUBLIN));
        assertEquals(first.previous().from(),first.previous().to());
    }
    @Test void dueThresholdsDoNotInventMileage() {
        var date=LocalDate.of(2026,12,25);
        var dueKm=new BigDecimal("20000");
        assertEquals("UNKNOWN",VehicleProfile.status(true,date.plusDays(2),dueKm,date,null));
        assertEquals("OVERDUE",VehicleProfile.status(true,date.minusDays(1),dueKm,date,null));
        assertEquals("DUE",VehicleProfile.status(true,date,dueKm,date,null));
        assertEquals("UNKNOWN",VehicleProfile.status(true,null,dueKm,date,reading(date.minusDays(1),"19000")));
        assertEquals("DUE",VehicleProfile.status(true,null,dueKm,date,reading(date.minusDays(1),"20000")));
        assertEquals("OVERDUE",VehicleProfile.status(true,null,dueKm,date,reading(date,"21000")));
        assertEquals("UPCOMING",VehicleProfile.status(true,null,dueKm,date,reading(date,"19000")));
        assertEquals("INACTIVE",VehicleProfile.status(false,date.minusDays(1),dueKm,date,null));
    }
    private static VehicleProfile.Odometer reading(LocalDate date,String km) {
        return new VehicleProfile.Odometer(UUID.randomUUID(),date,new BigDecimal(km),"Confirmed",1,OffsetDateTime.now());
    }
}
