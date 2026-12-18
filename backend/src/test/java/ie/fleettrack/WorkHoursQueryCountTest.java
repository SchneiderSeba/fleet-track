package ie.fleettrack;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.oauth2.jwt.Jwt;
import static org.junit.jupiter.api.Assertions.*;

class WorkHoursQueryCountTest {
    private final Jwt jwt=Jwt.withTokenValue("fixture").header("alg","none")
        .claim("org","test").claim("role","ADMIN").build();

    private static final class CountingJdbc extends JdbcTemplate {
        final List<Map<String,Object>> shifts=new ArrayList<>();
        int summaries, details, scopes;

        CountingJdbc(int count) {
            for (int i=0;i<count;i++) {
                var row=new LinkedHashMap<String,Object>();
                row.put("id",new UUID(0,i+1));
                row.put("started_at","2025-02-01T10:00:00.123456Z");
                shifts.add(row);
            }
        }

        @Override public List<Map<String,Object>> queryForList(String sql,Object... args) {
            if (sql.contains("WITH page AS")) {
                summaries++;
                return shifts;
            }
            if (sql.contains("work_pulses") || sql.contains("FROM work_corrections")) {
                details++;
                return List.of();
            }
            throw new AssertionError(sql);
        }

        @Override public <T> T queryForObject(String sql,Class<T> type,Object... args) {
            assertTrue(sql.contains("SELECT EXISTS"));
            assertEquals("test",args[0]);
            scopes++;
            return type.cast(true);
        }
    }

    @Test void summaryUsesOneQueryAndCursorIsLastDeliveredShift() {
        var db=new CountingJdbc(26);
        var page=new WorkHours(db,null).page(jwt,25,null,null);
        assertEquals(25,page.items().size());
        assertEquals(new UUID(0,25),page.next().id());
        assertEquals("2025-02-01T10:00:00.123456Z",page.next().startedAt());
        assertFalse(page.items().getFirst().containsKey("interruptions"));
        assertEquals(1,db.summaries);
        assertEquals(0,db.details+db.scopes);
    }

    @Test void legacyListUsesThreeQueriesForOneOrTwoHundredShifts() {
        for (int count : List.of(1,200)) {
            var db=new CountingJdbc(count);
            var rows=new WorkHours(db,null).list(jwt);
            assertEquals(count,rows.size());
            assertEquals(List.of(),rows.getLast().get("corrections"));
            assertEquals(1,db.summaries);
            assertEquals(2,db.details);
            assertEquals(0,db.scopes);
        }
    }

    @Test void detailsUseOneScopeCheckAndTwoDetailQueries() {
        var db=new CountingJdbc(0);
        var details=new WorkHours(db,null).details(jwt,new UUID(0,1));
        assertEquals(List.of(),details.interruptions());
        assertEquals(List.of(),details.corrections());
        assertEquals(1,db.scopes);
        assertEquals(2,db.details);
        assertEquals(0,db.summaries);
    }
}
