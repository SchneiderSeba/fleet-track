package ie.fleettrack;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/admin/inventory")
class Inventory {
    private final JdbcTemplate db;
    private final Tracking tracking;

    Inventory(JdbcTemplate db, Tracking tracking) { this.db=db; this.tracking=tracking; }

    record ItemInput(String sku,String name,String unit,BigDecimal minimumStock,boolean serialized) {}
    record LocationInput(String name,String vehicleId) {}
    record MovementInput(Long itemId,Long locationId,Long destinationId,String kind,BigDecimal quantity,
                         BigDecimal unitCost,String reason,UUID operationId) {}
    record Item(long id,String sku,String name,String unit,BigDecimal minimumStock,boolean serialized) {}
    record Location(long id,String name,String vehicleId) {}
    record Balance(long itemId,long locationId,BigDecimal quantity,BigDecimal averageCost) {}
    record Movement(long id,long itemId,long locationId,String vehicleId,BigDecimal delta,BigDecimal balanceAfter,
                    String kind,String actor,String reason,BigDecimal unitCost,OffsetDateTime changedAt) {}
    record Vehicle(String id,String name) {}
    record VehicleCost(String vehicleId,BigDecimal knownCost,long unpricedMovements) {}
    record Snapshot(List<Item> items,List<Location> locations,List<Balance> balances,List<Movement> movements,
                    List<Vehicle> vehicles,List<VehicleCost> vehicleCosts) {}

    record MovementPage(List<Movement> items,String nextBeforeId) {}

    @GetMapping("/movements/page")
    MovementPage movementPage(@AuthenticationPrincipal Jwt jwt,
                              @RequestParam(required=false) Long locationId,
                              @RequestParam(required=false) Long beforeId,
                              @RequestParam(defaultValue="25") int limit) {
        String org=org(jwt);
        if (limit<1 || limit>100 || locationId!=null && locationId<=0 || beforeId!=null && beforeId<=0)
            throw problem(HttpStatus.BAD_REQUEST,"Invalid movement history page.");
        var args=new java.util.ArrayList<Object>();
        args.add(org);
        // Only fixed SQL clauses are concatenated; all request values are bound.
        String sql="""
            SELECT id,item_id,location_id,vehicle_id,delta,balance_after,kind,actor,reason,unit_cost,changed_at
            FROM inventory_movements WHERE organization_id=?
            """;
        if (locationId!=null) { sql+=" AND location_id=?"; args.add(locationId); }
        if (beforeId!=null) { sql+=" AND id<?"; args.add(beforeId); }
        args.add(limit+1);
        var rows=db.query(sql+" ORDER BY id DESC LIMIT ?",Inventory::movement,args.toArray());
        var page=rows.subList(0,Math.min(rows.size(),limit));
        // A decimal string preserves the bigint cursor even in JavaScript clients.
        return new MovementPage(page,rows.size()>limit ? Long.toString(page.getLast().id()) : null);
    }

    private static Movement movement(java.sql.ResultSet r,int n) throws java.sql.SQLException {
        return new Movement(r.getLong(1),r.getLong(2),r.getLong(3),r.getString(4),r.getBigDecimal(5),
            r.getBigDecimal(6),r.getString(7),r.getString(8),r.getString(9),r.getBigDecimal(10),
            r.getObject(11,OffsetDateTime.class));
    }

    @GetMapping
    Snapshot snapshot(@AuthenticationPrincipal Jwt jwt,@RequestParam(defaultValue="true") boolean includeMovements) {
        String org=org(jwt);
        return new Snapshot(
            db.query("SELECT * FROM inventory_items WHERE organization_id=? ORDER BY name,id",
                (r,n)->new Item(r.getLong("id"),r.getString("sku"),r.getString("name"),r.getString("unit"),
                    r.getBigDecimal("minimum_stock"),r.getBoolean("serialized")),org),
            db.query("""
                SELECT l.id,coalesce(v.name,l.name),l.vehicle_id FROM inventory_locations l
                LEFT JOIN vehicles v ON v.organization_id=l.organization_id AND v.id=l.vehicle_id
                WHERE l.organization_id=? ORDER BY l.vehicle_id IS NOT NULL,l.name,l.id
                """,(r,n)->new Location(r.getLong(1),r.getString(2),r.getString(3)),org),
            db.query("""
                SELECT item_id,location_id,quantity,avg_unit_cost FROM inventory_balances WHERE organization_id=?
                AND quantity>0 ORDER BY item_id,location_id
                """,(r,n)->new Balance(r.getLong(1),r.getLong(2),r.getBigDecimal(3),r.getBigDecimal(4)),org),
            includeMovements ? db.query("""
                SELECT id,item_id,location_id,vehicle_id,delta,balance_after,kind,actor,reason,unit_cost,changed_at
                FROM inventory_movements WHERE organization_id=? ORDER BY id DESC LIMIT 100
                """,Inventory::movement,org) : List.of(),
            db.query("""
                SELECT id,name FROM vehicles WHERE organization_id=? AND id NOT LIKE 'phone-%'
                AND NOT EXISTS(SELECT 1 FROM simulator_slots s WHERE vehicles.organization_id='demo' AND s.device_id=vehicles.id)
                ORDER BY name,id
                """,(r,n)->new Vehicle(r.getString(1),r.getString(2)),org),
            db.query("""
                SELECT vehicle_id,round(coalesce(sum(-delta*unit_cost),0),2),count(*) FILTER(WHERE unit_cost IS NULL)
                FROM inventory_movements WHERE organization_id=? AND kind='CONSUME' AND vehicle_id IS NOT NULL
                GROUP BY vehicle_id ORDER BY vehicle_id
                """,(r,n)->new VehicleCost(r.getString(1),r.getBigDecimal(2),r.getLong(3)),org));
    }

    @PostMapping("/items")
    @ResponseStatus(HttpStatus.CREATED)
    @Transactional
    long createItem(@AuthenticationPrincipal Jwt jwt,@RequestBody ItemInput input) {
        String org=org(jwt);
        try {
            long id=db.queryForObject("""
                INSERT INTO inventory_items(organization_id,sku,name,unit,minimum_stock,serialized)
                VALUES (?,?,?,?,?,?) RETURNING id
                """,Long.class,org,label(input.sku(),48),label(input.name(),120),label(input.unit(),24),
                amount(input.minimumStock(),3),input.serialized());
            tracking.audit(jwt,"inventory:item:create:"+id);
            return id;
        } catch (DuplicateKeyException e) { throw problem(HttpStatus.CONFLICT,"That SKU is already in use."); }
    }

    @PutMapping("/items/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Transactional
    void editItem(@AuthenticationPrincipal Jwt jwt,@PathVariable long id,@RequestBody ItemInput input) {
        String org=org(jwt);
        try {
            String existingUnit=db.query("""
                SELECT unit FROM inventory_items WHERE organization_id=? AND id=? FOR UPDATE
                """,(r,n)->r.getString(1),org,id).stream().findFirst()
                .orElseThrow(()->problem(HttpStatus.NOT_FOUND,"Inventory item not found."));
            if (!existingUnit.equals(label(input.unit(),24)))
                throw problem(HttpStatus.CONFLICT,"The unit of measure is fixed when an item is created. Create a new item for another unit.");
            db.update("""
                UPDATE inventory_items SET sku=?,name=?,minimum_stock=? WHERE organization_id=? AND id=?
                """,label(input.sku(),48),label(input.name(),120),amount(input.minimumStock(),3),org,id);
            tracking.audit(jwt,"inventory:item:edit:"+id);
        } catch (DuplicateKeyException e) { throw problem(HttpStatus.CONFLICT,"That SKU is already in use."); }
    }

    @PostMapping("/locations")
    @ResponseStatus(HttpStatus.CREATED)
    @Transactional
    long createLocation(@AuthenticationPrincipal Jwt jwt,@RequestBody LocationInput input) {
        String org=org(jwt);
        String vehicle=input.vehicleId();
        String name=vehicle==null ? label(input.name(),120) : db.query("""
            SELECT name FROM vehicles WHERE organization_id=? AND id=? AND id NOT LIKE 'phone-%'
            AND NOT EXISTS(SELECT 1 FROM simulator_slots s WHERE vehicles.organization_id='demo' AND s.device_id=vehicles.id)
            FOR KEY SHARE
            """,(r,n)->r.getString(1),org,vehicle).stream().findFirst()
                .orElseThrow(()->problem(HttpStatus.NOT_FOUND,"Real vehicle not found."));
        try {
            long id=db.queryForObject("INSERT INTO inventory_locations(organization_id,name,vehicle_id) VALUES (?,?,?) RETURNING id",
                Long.class,org,label(name,120),vehicle);
            tracking.audit(jwt,"inventory:location:create:"+id);
            return id;
        } catch (DuplicateKeyException e) { throw problem(HttpStatus.CONFLICT,"This depot or vehicle already has a location."); }
    }

    // A distinct route keeps a new frontend safe during a rolling deployment:
    // an old backend responds 404 instead of silently ignoring operationId.
    @PostMapping("/movements/idempotent")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Transactional(isolation=Isolation.READ_COMMITTED)
    void moveIdempotent(@AuthenticationPrincipal Jwt jwt,@RequestBody MovementInput input) {
        org(jwt);
        if (input.operationId()==null) throw problem(HttpStatus.BAD_REQUEST,"A movement request ID is required.");
        move(jwt,input);
    }

    @PostMapping("/movements")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Transactional(isolation=Isolation.READ_COMMITTED)
    void move(@AuthenticationPrincipal Jwt jwt,@RequestBody MovementInput input) {
        String org=org(jwt);
        long item=id(input.itemId()), location=id(input.locationId());
        String reason=label(input.reason(),300);
        BigDecimal quantity=amount(input.quantity(),3);
        String kind=input.kind()==null ? "" : input.kind();
        if (!List.of("ADJUST","CONSUME","ENTRY","TRANSFER").contains(kind) ||
            quantity.signum()==0 && !kind.equals("ADJUST"))
            throw problem(HttpStatus.BAD_REQUEST,"Choose a movement and enter a positive quantity.");
        String actor=jwt.getSubject();
        // Claim the request before changing any balances. A conflicting INSERT
        // waits for the winning transaction; a subsequent statement at READ
        // COMMITTED can see its committed payload. Rollback also removes the claim.
        if (input.operationId()!=null && !claimMovement(org,((Number)jwt.getClaims().get("uid")).longValue(),input,item,location,reason,quantity,kind))
            return; // identical successful operation: same 204, no ledger writes
        if (kind.equals("TRANSFER")) {
            long target=id(input.destinationId());
            if (target==location) throw problem(HttpStatus.BAD_REQUEST,"Choose a different destination.");
            // The paired ledger rows are in one transaction. Read the source
            // valuation from the just-written outbound movement (even if now zero).
            change(org,item,location,quantity.negate(),"TRANSFER_OUT",actor,reason,null);
            var cost=db.queryForObject("""
                SELECT unit_cost FROM inventory_movements WHERE organization_id=? AND item_id=? AND location_id=?
                ORDER BY id DESC LIMIT 1
                """,BigDecimal.class,org,item,location);
            change(org,item,target,quantity,"TRANSFER_IN",actor,reason,cost);
        } else if (kind.equals("ADJUST")) {
            var serialized=db.query("""
                SELECT serialized FROM inventory_items WHERE organization_id=? AND id=? FOR UPDATE
                """,(r,n)->r.getBoolean(1),org,item).stream().findFirst()
                .orElseThrow(()->problem(HttpStatus.NOT_FOUND,"Inventory item not found."));
            if (serialized) throw problem(HttpStatus.BAD_REQUEST,"Use the serial equipment screen.");
            if (!Boolean.TRUE.equals(db.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM inventory_locations WHERE organization_id=? AND id=?)
                """,Boolean.class,org,location))) throw problem(HttpStatus.NOT_FOUND,"Inventory location not found.");
            var current=db.query("""
                SELECT quantity FROM inventory_balances WHERE organization_id=? AND item_id=? AND location_id=?
                """,(r,n)->r.getBigDecimal(1),org,item,location).stream().findFirst().orElse(BigDecimal.ZERO);
            BigDecimal delta=quantity.subtract(current);
            if (delta.signum()==0) throw problem(HttpStatus.CONFLICT,"The count matches the recorded balance.");
            change(org,item,location,delta,kind,actor,reason,
                delta.signum()>0 && input.unitCost()!=null ? amount(input.unitCost(),8) : null);
        } else {
            change(org,item,location,kind.equals("CONSUME") ? quantity.negate() : quantity,kind,actor,reason,
                kind.equals("ENTRY") && input.unitCost()!=null ? amount(input.unitCost(),8) : null);
        }
    }

    private boolean claimMovement(String org,long account,MovementInput input,long item,long location,
                                  String reason,BigDecimal quantity,String kind) {
        BigDecimal cost=input.unitCost()==null ? null : amount(input.unitCost(),8);
        var operation=input.operationId();
        int claimed=db.update("""
            INSERT INTO inventory_movement_requests(organization_id,operation_id,account_id,item_id,location_id,
                destination_id,kind,quantity,unit_cost,reason)
            VALUES (?,?,?,?,?,?,?,?,?,?) ON CONFLICT (organization_id,operation_id) DO NOTHING
            """,org,operation,account,item,location,input.destinationId(),kind,quantity,cost,reason);
        if (claimed==1) return true;
        boolean same=Boolean.TRUE.equals(db.queryForObject("""
            SELECT account_id=? AND item_id=? AND location_id=? AND destination_id IS NOT DISTINCT FROM CAST(? AS bigint)
                AND kind=? AND quantity=? AND unit_cost IS NOT DISTINCT FROM CAST(? AS numeric) AND reason=?
            FROM inventory_movement_requests WHERE organization_id=? AND operation_id=?
            """,Boolean.class,account,item,location,input.destinationId(),kind,quantity,cost,reason,org,operation));
        if (!same) throw problem(HttpStatus.CONFLICT,"This movement request ID was already used with a different payload or account.");
        return false;
    }

    private void change(String org,long item,long location,BigDecimal delta,String kind,String actor,String reason,BigDecimal cost) {
        try {
            db.queryForObject("SELECT inventory_change(?,?,?,?,?,?,?,?)",BigDecimal.class,
                org,item,location,delta,kind,actor,reason,cost);
        } catch (DataAccessException failure) {
            if (failure.getMostSpecificCause() instanceof java.sql.SQLException sql) {
                switch (sql.getSQLState()) {
                    case "FT404" -> throw problem(HttpStatus.NOT_FOUND,"Item or location not found.");
                    case "FT409" -> throw problem(HttpStatus.CONFLICT,"Not enough stock at this location.");
                    case "FT400" -> throw problem(HttpStatus.BAD_REQUEST,"Invalid quantity, cost, or movement for this item.");
                    default -> { }
                }
            }
            throw failure;
        }
    }

    private static BigDecimal amount(BigDecimal value,int scale) {
        if (value==null || value.signum()<0 || value.stripTrailingZeros().scale()>scale ||
            value.compareTo(new BigDecimal("1000000000000"))>=0)
            throw problem(HttpStatus.BAD_REQUEST,"Enter a non-negative number within the allowed precision.");
        return value.stripTrailingZeros();
    }

    private static long id(Long id) {
        if (id==null || id<=0) throw problem(HttpStatus.BAD_REQUEST,"Select an item and location.");
        return id;
    }

    private static String label(String value,int max) {
        if (value==null || value.isBlank() || value.strip().length()>max)
            throw problem(HttpStatus.BAD_REQUEST,"A required name, unit, SKU or reason is missing or too long.");
        return value.strip();
    }

    private static String org(Jwt jwt) {
        Tracking.requireAdmin(jwt);
        return jwt.getClaimAsString("org");
    }

    private static ResponseStatusException problem(HttpStatus status,String message) {
        return new ResponseStatusException(status,message);
    }
}
