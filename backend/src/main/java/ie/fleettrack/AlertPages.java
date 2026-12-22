package ie.fleettrack;

import java.time.DateTimeException;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.function.Function;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.web.server.ResponseStatusException;

/** Call inside the controller's repeatable-read transaction for matching count and page snapshots. */
final class AlertPages {
    enum Source { OPERATIONAL("operational_incidents"), INVENTORY("inventory_alerts");
        final String table;
        Source(String table) { this.table=table; }
    }
    record Cursor(OffsetDateTime openedAt,UUID id) {}
    record Page<T>(List<T> items,Cursor next,long openCount) {}

    static <T> Page<T> read(JdbcTemplate db,Source source,String org,String status,int limit,
                            String beforeAt,UUID beforeId,String columns,RowMapper<T> mapper,
                            Function<T,Cursor> cursor) {
        if (limit<1 || limit>100 || (beforeAt==null)!=(beforeId==null))
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"Provide a complete cursor and a limit from 1 to 100.");
        String condition=switch (status) {
            case "all" -> "";
            case "open" -> " AND i.closed_at IS NULL";
            case "closed" -> " AND i.closed_at IS NOT NULL";
            default -> throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"Invalid incident status.");
        };
        var args=new ArrayList<Object>();
        args.add(org);
        if (beforeAt!=null) {
            try {
                var at=OffsetDateTime.parse(beforeAt);
                if (at.getYear()<1 || at.getYear()>9999) throw new DateTimeException("Invalid year");
                args.add(at); args.add(beforeId);
                condition+=" AND (i.opened_at,i.id)<(?,?)";
            } catch (DateTimeException malformed) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"Invalid alert cursor.");
            }
        }
        args.add(limit+1);
        // Only fixed internal column lists and the enum table name are interpolated.
        var rows=db.query("SELECT "+columns+" FROM "+source.table+" i WHERE i.organization_id=?"+
            condition+" ORDER BY i.opened_at DESC,i.id DESC LIMIT ?",mapper,args.toArray());
        long count=db.queryForObject("SELECT count(*) FROM "+source.table+
            " WHERE organization_id=? AND closed_at IS NULL",Long.class,org);
        if (rows.size()<=limit) return new Page<>(rows,null,count);
        var items=rows.subList(0,limit);
        return new Page<>(items,cursor.apply(items.getLast()),count);
    }
    private AlertPages() {}
}
