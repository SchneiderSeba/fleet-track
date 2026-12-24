package ie.fleettrack;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/admin")
class Purchasing {
    private final JdbcTemplate db;
    private final Tracking tracking;
    Purchasing(JdbcTemplate db, Tracking tracking) { this.db=db; this.tracking=tracking; }

    record Supplier(long id,String name,String contact) {}
    record SupplierRequest(String name,String contact) {}
    record Item(long id,String name,String unit) {}
    record Location(long id,String name) {}
    record Options(List<Supplier> suppliers,List<Item> items,List<Location> locations) {}
    record Order(long id,String supplier,String item,String unit,String location,BigDecimal ordered,BigDecimal received,
                 BigDecimal unitCost,LocalDate expectedDate) {}
    record OrderPage(List<Order> items,String nextBeforeId,long totalCount,long pendingCount,long receivedCount) {}
    private record OrderCounts(long pending,long received) {}
    record OrderRequest(Long supplierId,Long itemId,Long locationId,BigDecimal quantity,BigDecimal unitCost,LocalDate expectedDate) {}
    record ReceiptRequest(UUID operationId,BigDecimal quantity) {}
    record Receipt(BigDecimal received,BigDecimal remaining) {}
    record Alert(UUID id,String itemName,BigDecimal quantity,BigDecimal minimumStock,
                 OffsetDateTime openedAt,OffsetDateTime acknowledgedAt,OffsetDateTime closedAt) {}
    private record LockedOrder(long item,long location,BigDecimal ordered,BigDecimal received,BigDecimal unitCost) {}

    @GetMapping("/purchasing/options")
    Options options(@AuthenticationPrincipal Jwt jwt) {
        String org=org(jwt);
        return new Options(
            db.query("SELECT id,name,contact FROM inventory_suppliers WHERE organization_id=? ORDER BY name,id",
                (r,n)->new Supplier(r.getLong(1),r.getString(2),r.getString(3)),org),
            db.query("SELECT id,name,unit FROM inventory_items WHERE organization_id=? AND NOT serialized ORDER BY name,id",
                (r,n)->new Item(r.getLong(1),r.getString(2),r.getString(3)),org),
            db.query("SELECT id,name FROM inventory_locations WHERE organization_id=? ORDER BY name,id",
                (r,n)->new Location(r.getLong(1),r.getString(2)),org));
    }

    @PostMapping("/purchasing/suppliers")
    @ResponseStatus(HttpStatus.CREATED)
    @Transactional
    long supplier(@AuthenticationPrincipal Jwt jwt,@RequestBody SupplierRequest body) {
        String org=org(jwt);
        String name=body.name()==null?"":body.name().strip();
        String contact=body.contact()==null?null:body.contact().strip();
        if (name.isBlank() || name.length()>120 || (contact!=null && contact.length()>200))
            throw status(HttpStatus.BAD_REQUEST,"Provide a supplier name (up to 120 characters) and optional contact (up to 200).");
        try {
            Long id=db.queryForObject("""
                INSERT INTO inventory_suppliers(organization_id,name,contact,created_by) VALUES (?,?,?,?) RETURNING id
                """,Long.class,org,name,contact,jwt.getSubject());
            tracking.audit(jwt,"inventory:supplier:create:"+id);
            return id;
        } catch (DuplicateKeyException duplicate) {throw status(HttpStatus.CONFLICT,"A supplier with this name already exists.");}
    }

    @GetMapping("/purchasing/orders")
    List<Order> orders(@AuthenticationPrincipal Jwt jwt) {
        // Preserve the bounded legacy endpoint during rolling deployments.
        return db.query("SELECT "+ORDER_COLUMNS+ORDER_FROM+
            " ORDER BY (o.received<o.ordered) DESC,o.id DESC LIMIT 200",Purchasing::readOrder,org(jwt));
    }

    private static final String ORDER_COLUMNS="o.id,s.name,i.name,i.unit,l.name,o.ordered,o.received,o.unit_cost,o.expected_date ";
    private static final String ORDER_FROM="""
        FROM inventory_purchase_orders o
        JOIN inventory_suppliers s ON s.organization_id=o.organization_id AND s.id=o.supplier_id
        JOIN inventory_items i ON i.organization_id=o.organization_id AND i.id=o.item_id
        JOIN inventory_locations l ON l.organization_id=o.organization_id AND l.id=o.location_id
        WHERE o.organization_id=?
        """;

    @GetMapping("/purchasing/orders/page")
    @Transactional(readOnly=true,isolation=Isolation.REPEATABLE_READ)
    OrderPage orderPage(@AuthenticationPrincipal Jwt jwt,
            @RequestParam(defaultValue="all") String status,
            @RequestParam(required=false) Long supplierId,
            @RequestParam(required=false) @DateTimeFormat(iso=DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam(required=false) @DateTimeFormat(iso=DateTimeFormat.ISO.DATE) LocalDate to,
            @RequestParam(required=false) String search,
            @RequestParam(required=false) Long beforeId,
            @RequestParam(defaultValue="25") int limit) {
        String org=org(jwt);
        String term=search==null?"":search.strip();
        if (!List.of("all","pending","received").contains(status) || limit<1 || limit>100 ||
            supplierId!=null && supplierId<=0 || beforeId!=null && beforeId<=0 ||
            from!=null && to!=null && from.isAfter(to) || term.length()>120)
            throw status(HttpStatus.BAD_REQUEST,"Invalid purchase order page or filters.");
        var args=new ArrayList<Object>();
        args.add(org);
        String where=ORDER_FROM;
        if (supplierId!=null) { where+=" AND o.supplier_id=?"; args.add(supplierId); }
        if (from!=null) { where+=" AND o.expected_date>=?"; args.add(from); }
        if (to!=null) { where+=" AND o.expected_date<=?"; args.add(to); }
        if (!term.isEmpty()) {
            // #123 is an exact order number; unprefixed search also matches
            // supplier, item, SKU and destination as literal, case-insensitive text.
            if (term.matches("#[0-9]+")) {
                where+=" AND CAST(o.id AS text)=?";
                args.add(term.substring(1));
            } else {
                where+=" "+"""
                    AND (CAST(o.id AS text)=? OR strpos(lower(s.name),lower(?))>0
                    OR strpos(lower(i.name),lower(?))>0 OR strpos(lower(i.sku),lower(?))>0
                    OR strpos(lower(l.name),lower(?))>0)
                    """;
                for (int j=0;j<5;j++) args.add(term);
            }
        }
        // Counts reflect all matching orders independent of cursor and the
        // selected status, within the same consistent read as the page itself.
        var counts=db.queryForObject("SELECT count(*) FILTER(WHERE o.received<o.ordered),"+
            "count(*) FILTER(WHERE o.received=o.ordered) "+where,
            (r,n)->new OrderCounts(r.getLong(1),r.getLong(2)),args.toArray());
        long total=counts.pending()+counts.received();
        if (status.equals("pending")) { where+=" AND o.received<o.ordered"; total=counts.pending(); }
        if (status.equals("received")) { where+=" AND o.received=o.ordered"; total=counts.received(); }
        if (beforeId!=null) { where+=" AND o.id<?"; args.add(beforeId); }
        args.add(limit+1);
        // ID is immutable while a delivery changes status. No offset shifts.
        var rows=db.query("SELECT "+ORDER_COLUMNS+where+" ORDER BY o.id DESC LIMIT ?",Purchasing::readOrder,args.toArray());
        var page=rows.subList(0,Math.min(rows.size(),limit));
        return new OrderPage(page,rows.size()>limit?Long.toString(page.getLast().id()):null,
            total,counts.pending(),counts.received());
    }

    private static Order readOrder(java.sql.ResultSet r,int n) throws SQLException {
        return new Order(r.getLong(1),r.getString(2),r.getString(3),r.getString(4),r.getString(5),r.getBigDecimal(6),
            r.getBigDecimal(7),r.getBigDecimal(8),r.getObject(9,LocalDate.class));
    }

    @PostMapping("/purchasing/orders")
    @ResponseStatus(HttpStatus.CREATED)
    @Transactional
    long order(@AuthenticationPrincipal Jwt jwt,@RequestBody OrderRequest body) {
        String org=org(jwt);
        if (body.supplierId()==null||body.itemId()==null||body.locationId()==null||body.expectedDate()==null
            || !decimal(body.quantity(),3,false)||!decimal(body.unitCost(),4,true))
            throw status(HttpStatus.BAD_REQUEST,"Provide a supplier, non-serialized item, destination, quantity, unit price, and expected date.");
        var ids=db.query("""
            INSERT INTO inventory_purchase_orders(organization_id,supplier_id,item_id,location_id,ordered,unit_cost,expected_date,created_by)
            SELECT s.organization_id,s.id,i.id,l.id,?,?,?,?
            FROM inventory_suppliers s
            JOIN inventory_items i ON i.organization_id=s.organization_id AND i.id=? AND NOT i.serialized
            JOIN inventory_locations l ON l.organization_id=s.organization_id AND l.id=?
            WHERE s.organization_id=? AND s.id=? RETURNING id
            """,(r,n)->r.getLong(1),body.quantity(),body.unitCost(),body.expectedDate(),jwt.getSubject(),
                body.itemId(),body.locationId(),org,body.supplierId());
        if (ids.isEmpty()) throw status(HttpStatus.NOT_FOUND,"Supplier, eligible item, or destination not found.");
        long id=ids.getFirst();
        tracking.audit(jwt,"inventory:order:create:"+id);
        return id;
    }

    @PostMapping("/purchasing/orders/{id}/receipts")
    @Transactional
    Receipt receive(@AuthenticationPrincipal Jwt jwt,@PathVariable long id,@RequestBody ReceiptRequest body) {
        String org=org(jwt);
        if (body.operationId()==null || !decimal(body.quantity(),3,false))
            throw status(HttpStatus.BAD_REQUEST,"Provide a request ID and a positive quantity (up to 3 decimal places).");
        var rows=db.query("""
            SELECT item_id,location_id,ordered,received,unit_cost FROM inventory_purchase_orders
            WHERE organization_id=? AND id=? FOR UPDATE
            """,(r,n)->new LockedOrder(r.getLong(1),r.getLong(2),r.getBigDecimal(3),r.getBigDecimal(4),r.getBigDecimal(5)),org,id);
        if(rows.isEmpty()) throw status(HttpStatus.NOT_FOUND,"Purchase order not found.");
        var order=rows.getFirst();
        var prior=db.query("""
            SELECT quantity FROM inventory_purchase_receipts WHERE organization_id=? AND order_id=? AND operation_id=?
            """,(r,n)->r.getBigDecimal(1),org,id,body.operationId());
        if (!prior.isEmpty()) {
            if (prior.getFirst().compareTo(body.quantity())!=0)
                throw status(HttpStatus.CONFLICT,"This request ID was already used with a different quantity.");
            return new Receipt(order.received(),order.ordered().subtract(order.received()));
        }
        var received=order.received().add(body.quantity());
        if(received.compareTo(order.ordered())>0) throw status(HttpStatus.CONFLICT,"The delivery exceeds this order's outstanding quantity.");
        try {
            db.queryForObject("SELECT inventory_change(?,?,?,?,?,?,?,?)",BigDecimal.class,
                org,order.item(),order.location(),body.quantity().stripTrailingZeros(),"PURCHASE",jwt.getSubject(),
                "Purchase order #"+id+" / "+body.operationId(),order.unitCost());
        } catch (DataAccessException failure) {
            if (failure.getMostSpecificCause() instanceof SQLException sql) {
                switch (sql.getSQLState()) {
                    case "FT404" -> throw status(HttpStatus.NOT_FOUND,"Inventory item or location not found.");
                    case "FT400" -> throw status(HttpStatus.BAD_REQUEST,"The delivery cannot be added to this stock balance.");
                    case "FT409" -> throw status(HttpStatus.CONFLICT,"The stock balance changed; retry the delivery.");
                }
            }
            throw failure;
        }
        db.update("""
            INSERT INTO inventory_purchase_receipts(organization_id,order_id,operation_id,quantity,received_by)
            VALUES (?,?,?,?,?)
            """,org,id,body.operationId(),body.quantity(),jwt.getSubject());
        db.update("UPDATE inventory_purchase_orders SET received=? WHERE organization_id=? AND id=?",received,org,id);
        tracking.audit(jwt,"inventory:order:receive:"+id+":"+body.operationId());
        return new Receipt(received,order.ordered().subtract(received));
    }

    @Scheduled(fixedDelayString="${FLEET_ALERT_SCAN_MILLIS:5000}",initialDelayString="${FLEET_ALERT_SCAN_MILLIS:5000}")
    void reconcile() {db.query("SELECT evaluate_inventory_alerts()",rows->{});}

    @GetMapping("/alerts/inventory")
    List<Alert> alerts(@AuthenticationPrincipal Jwt jwt) {
        return db.query("""
            SELECT id,item_name,quantity,minimum_stock,opened_at,acknowledged_at,closed_at
            FROM inventory_alerts WHERE organization_id=?
            ORDER BY (closed_at IS NULL) DESC,opened_at DESC,id DESC LIMIT 200
            """,(r,n)->new Alert(r.getObject(1,UUID.class),r.getString(2),r.getBigDecimal(3),r.getBigDecimal(4),
                r.getObject(5,OffsetDateTime.class),r.getObject(6,OffsetDateTime.class),r.getObject(7,OffsetDateTime.class)),org(jwt));
    }

    @GetMapping("/alerts/inventory/page")
    @Transactional(readOnly=true,isolation=Isolation.REPEATABLE_READ)
    AlertPages.Page<Alert> alertsPage(@AuthenticationPrincipal Jwt jwt,
            @RequestParam(defaultValue="all") String status,
            @RequestParam(defaultValue="25") int limit,
            @RequestParam(required=false) String beforeAt,@RequestParam(required=false) UUID beforeId) {
        return AlertPages.read(db,AlertPages.Source.INVENTORY,org(jwt),status,limit,beforeAt,beforeId,
            "i.id,i.item_name,i.quantity,i.minimum_stock,i.opened_at,i.acknowledged_at,i.closed_at",
            (r,n)->new Alert(r.getObject(1,UUID.class),r.getString(2),r.getBigDecimal(3),r.getBigDecimal(4),
                r.getObject(5,OffsetDateTime.class),r.getObject(6,OffsetDateTime.class),r.getObject(7,OffsetDateTime.class)),
            i->new AlertPages.Cursor(i.openedAt(),i.id()));
    }

    @PostMapping("/alerts/inventory/{id}/acknowledge")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Transactional
    void acknowledge(@AuthenticationPrincipal Jwt jwt,@PathVariable UUID id) {
        String org=org(jwt);
        if(db.update("""
            UPDATE inventory_alerts SET acknowledged_at=now(),acknowledged_by=?
            WHERE organization_id=? AND id=? AND closed_at IS NULL AND acknowledged_at IS NULL
            """,jwt.getSubject(),org,id)==1) {
            tracking.audit(jwt,"inventory:alert:acknowledge:"+id);
            return;
        }
        var rows=db.query("SELECT acknowledged_at IS NOT NULL FROM inventory_alerts WHERE organization_id=? AND id=?",
                (r,n)->r.getBoolean(1),org,id);
        if(rows.isEmpty()) throw status(HttpStatus.NOT_FOUND,"Stock alert not found.");
        if(!rows.getFirst()) throw status(HttpStatus.CONFLICT,"This stock alert has already recovered.");
    }

    private static String org(Jwt jwt) {Tracking.requireAdmin(jwt);return jwt.getClaimAsString("org");}
    private static boolean decimal(BigDecimal value,int scale,boolean free) {
        return value!=null && (free?value.signum()>=0:value.signum()>0) &&
            (value.signum()==0 || (value.precision()-value.scale()<=15-scale && value.stripTrailingZeros().scale()<=scale));
    }
    private static ResponseStatusException status(HttpStatus status,String message) {return new ResponseStatusException(status,message);}
}
