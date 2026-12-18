package ie.fleettrack;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.lang.reflect.Proxy;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.security.oauth2.jwt.Jwt;
import static org.junit.jupiter.api.Assertions.*;

class WorkHoursQueryCountTest {
    private final Jwt jwt=Jwt.withTokenValue("fixture").header("alg","none")
        .claim("org","test").claim("role","ADMIN").build();

    private static final class CountingJdbc extends JdbcTemplate {
        final int count;
        int summaries, details, scopes;

        CountingJdbc(int count) { this.count=count; }

        private ResultSet shift(int index) {
            return (ResultSet) Proxy.newProxyInstance(ResultSet.class.getClassLoader(),new Class<?>[]{ResultSet.class},
                (ignored,method,args)->switch(method.getName()) {
                    case "getObject" -> "id".equals(args[0]) ? new UUID(0,index+1) : null;
                    case "getString" -> "started_at".equals(args[0]) ? "2025-02-01T10:00:00.123456Z" : null;
                    case "getTimestamp" -> null;
                    case "getLong" -> 0L;
                    case "getBoolean" -> false;
                    default -> throw new AssertionError(method.getName());
                });
        }

        @Override public <T> List<T> query(String sql,RowMapper<T> mapper,Object... args) {
            if (sql.contains("WITH page AS")) {
                summaries++;
                var shifts=new ArrayList<T>();
                try {
                    for(int i=0;i<count;i++) shifts.add(mapper.mapRow(shift(i),i));
                } catch (SQLException failure) {
                    throw new AssertionError(failure);
                }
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
        assertFalse(new ObjectMapper().valueToTree(page.items().getFirst()).has("interruptions"));
        assertEquals(1,db.summaries);
        assertEquals(0,db.details+db.scopes);
    }

    @Test void legacyListUsesThreeQueriesForOneOrTwoHundredShifts() {
        for (int count : List.of(1,200)) {
            var db=new CountingJdbc(count);
            var rows=new WorkHours(db,null).list(jwt);
            assertEquals(count,rows.size());
            assertEquals(List.of(),rows.getLast().corrections());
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
