package ie.fleettrack;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Locale;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;

@RestController
class EquipmentController {
    private final JdbcTemplate db;
    EquipmentController(JdbcTemplate db) { this.db=db; }

    record Option(long id,String name) {}
    record Registration(Long itemId,Long locationId,String serial) {}
    record Issue(Long equipmentId,Long driverId,String reason) {}
    record Equipment(long id,String serial,String name,long itemId,long locationId,String location,
                     boolean available,String condition) {}
    record Assignment(long id,long equipmentId,String serial,String name,String driver,OffsetDateTime issuedAt,
                      String issueReason,OffsetDateTime receivedAt,String receiptCondition,String receiptNote,boolean receiptPhoto,
                      OffsetDateTime returnedAt,String returnCondition,String returnNote,boolean returnPhoto,
                      Long recoveredBy,String recoveryReason) {}
    record AdminView(List<Option> items,List<Option> locations,List<Option> drivers,List<Equipment> equipment,
                     List<Assignment> assignments) {}

    private String org(Jwt jwt) { return jwt.getClaimAsString("org"); }
    private long user(Jwt jwt) { return ((Number)jwt.getClaims().get("uid")).longValue(); }
    private static ResponseStatusException missing() { return new ResponseStatusException(HttpStatus.NOT_FOUND); }
    private static ResponseStatusException conflict(String reason) { return new ResponseStatusException(HttpStatus.CONFLICT,reason); }
    private static String value(String input,int max,boolean required) {
        if (input==null || input.isBlank()) {
            if (!required) return null;
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"A required field is missing.");
        }
        var result=input.strip();
        if (result.length()>max) throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"Field is too long.");
        return result;
    }
    private List<Option> options(String query,String org) {
        return db.query(query,(r,i)->new Option(r.getLong(1),r.getString(2)),org);
    }

    private List<Assignment> assignments(Jwt jwt,boolean admin) {
        return db.query("""
            SELECT a.id,a.equipment_id,e.serial,i.name,coalesce(u.name,u.email),a.issued_at,a.issue_reason,
                   a.received_at,a.receipt_condition,a.receipt_note,a.receipt_photo IS NOT NULL,
                   a.returned_at,a.return_condition,a.return_note,a.return_photo IS NOT NULL,a.recovered_by,a.recovery_reason
            FROM equipment_assignments a JOIN inventory_equipment e
              ON e.organization_id=a.organization_id AND e.id=a.equipment_id
            JOIN inventory_items i ON i.id=e.item_id AND i.organization_id=e.organization_id
            JOIN users u ON u.id=a.driver_id AND u.organization_id=a.organization_id
            WHERE a.organization_id=?
            """ + (admin ? "" : " AND a.driver_id=? ")
                + " ORDER BY a.returned_at IS NOT NULL,a.id DESC ",
            (r,i)->new Assignment(r.getLong(1),r.getLong(2),r.getString(3),r.getString(4),r.getString(5),
                r.getObject(6,OffsetDateTime.class),r.getString(7),r.getObject(8,OffsetDateTime.class),
                r.getString(9),r.getString(10),r.getBoolean(11),r.getObject(12,OffsetDateTime.class),
                r.getString(13),r.getString(14),r.getBoolean(15),r.getObject(16,Long.class),r.getString(17)),
            admin?new Object[]{org(jwt)}:new Object[]{org(jwt),user(jwt)});
    }

    @GetMapping("/api/admin/equipment")
    AdminView admin(@AuthenticationPrincipal Jwt jwt) {
        String org=org(jwt);
        return new AdminView(options("SELECT id,name FROM inventory_items WHERE organization_id=? AND serialized ORDER BY name,id",org),
            options("SELECT id,name FROM inventory_locations WHERE organization_id=? AND vehicle_id IS NULL ORDER BY name,id",org),
            options("SELECT id,coalesce(name,email) FROM users WHERE organization_id=? AND role='DRIVER' AND enabled ORDER BY 2,id",org),
            db.query("""
                SELECT e.id,e.serial,i.name,e.item_id,e.location_id,l.name,e.available,e.condition FROM inventory_equipment e
                JOIN inventory_items i ON i.id=e.item_id AND i.organization_id=e.organization_id
                JOIN inventory_locations l ON l.id=e.location_id AND l.organization_id=e.organization_id
                WHERE e.organization_id=? ORDER BY i.name,e.serial
                """,(r,i)->new Equipment(r.getLong(1),r.getString(2),r.getString(3),r.getLong(4),r.getLong(5),
                    r.getString(6),r.getBoolean(7),r.getString(8)),org),assignments(jwt,true));
    }

    @GetMapping("/api/phone/equipment")
    List<Assignment> driver(@AuthenticationPrincipal Jwt jwt) { return assignments(jwt,false); }

    @PostMapping("/api/admin/equipment")
    @ResponseStatus(HttpStatus.CREATED)
    @Transactional
    void register(@AuthenticationPrincipal Jwt jwt,@RequestBody Registration input) {
        String org=org(jwt);
        String serial=value(input.serial(),120,true);
        require(input.itemId()); require(input.locationId());
        int rows;
        try {
            rows=db.update("""
                INSERT INTO inventory_equipment(organization_id,item_id,location_id,serial,created_by)
                SELECT i.organization_id,i.id,l.id,?,? FROM inventory_items i
                JOIN inventory_locations l ON l.organization_id=i.organization_id
                WHERE i.organization_id=? AND i.id=? AND l.id=? AND i.serialized AND l.vehicle_id IS NULL
                """,serial,user(jwt),org,input.itemId(),input.locationId());
        } catch (DuplicateKeyException err) { throw conflict("This serial number is already registered."); }
        if (rows!=1) throw missing();
        stock(jwt,input.itemId(),input.locationId(),1,"EQUIPMENT_IN","Registered serial "+serial);
    }

    @PostMapping("/api/admin/equipment/assignments")
    @ResponseStatus(HttpStatus.CREATED)
    @Transactional
    void issue(@AuthenticationPrincipal Jwt jwt,@RequestBody Issue input) {
        require(input.equipmentId()); require(input.driverId());
        String reason=value(input.reason(),500,true), org=org(jwt);
        var e=db.query("""
            SELECT id,item_id,location_id,available,serial FROM inventory_equipment
            WHERE id=? AND organization_id=? FOR UPDATE
            """,(r,i)->new State(r.getLong(1),r.getLong(2),r.getLong(3),r.getBoolean(4),r.getString(5)),input.equipmentId(),org)
            .stream().findFirst().orElseThrow(EquipmentController::missing);
        if (!e.available()) throw conflict("This serial is already assigned or unavailable.");
        int n=db.update("""
            INSERT INTO equipment_assignments(organization_id,equipment_id,driver_id,issued_by,issue_reason)
            SELECT organization_id,?,id,?,? FROM users WHERE organization_id=? AND id=? AND enabled AND role='DRIVER'
            """,e.id(),user(jwt),reason,org,input.driverId());
        if (n!=1) throw missing();
        db.update("UPDATE inventory_equipment SET available=false WHERE id=?",e.id());
        stock(jwt,e.item(),e.location(),-1,"EQUIPMENT_OUT","Issued serial "+e.serial());
    }

    private record State(long id,long item,long location,boolean available,String serial) {}
    private record Open(State equipment,boolean received,boolean returned,Long recoveredBy,String recoveryReason,String returnCondition) {}
    record Recovery(String condition,String reason) {}

    @PostMapping(value="/api/phone/equipment/{id}/{action}",consumes=MediaType.MULTIPART_FORM_DATA_VALUE)
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Transactional
    void confirm(@AuthenticationPrincipal Jwt jwt,@PathVariable long id,@PathVariable String action,
                 @RequestParam String condition,@RequestParam(required=false) String note,
                 @RequestParam(required=false) MultipartFile photo) {
        boolean returning=action.equals("return");
        if (!returning && !action.equals("receipt")) throw missing();
        var entry=db.query("""
            SELECT e.id,e.item_id,e.location_id,e.available,e.serial,a.received_at IS NOT NULL,a.returned_at IS NOT NULL,
                   a.recovered_by,a.recovery_reason,a.return_condition
            FROM equipment_assignments a JOIN inventory_equipment e ON e.id=a.equipment_id AND e.organization_id=a.organization_id
            WHERE a.id=? AND a.organization_id=? AND a.driver_id=? FOR UPDATE OF a,e
            """,(r,i)->new Open(new State(r.getLong(1),r.getLong(2),r.getLong(3),r.getBoolean(4),r.getString(5)),
                r.getBoolean(6),r.getBoolean(7),r.getObject(8,Long.class),r.getString(9),r.getString(10)),id,org(jwt),user(jwt)).stream().findFirst().orElseThrow(EquipmentController::missing);
        if (entry.recoveredBy()!=null) throw conflict("This assignment was closed by an administrator.");
        if (returning?entry.returned():entry.received()) return;
        if (returning && !entry.received()) throw conflict("Confirm receipt before recording a return.");
        String status=condition(condition);
        String memo=value(note,500,false);
        byte[] image=(photo==null || photo.isEmpty())?null:EquipmentEvidence.encode(photo);
        if (returning) {
            db.update("UPDATE equipment_assignments SET returned_at=now(),return_condition=?,return_note=?,return_photo=? WHERE id=?",
                status,memo,image,id);
            restoreStock(jwt,entry.equipment(),status,"Returned serial ");
        } else {
            db.update("UPDATE equipment_assignments SET received_at=now(),receipt_condition=?,receipt_note=?,receipt_photo=? WHERE id=?",
                status,memo,image,id);
        }
    }

    // Recovery records an actual return witnessed by an administrator, not an invented driver receipt.
    @PostMapping("/api/admin/equipment/{id}/recover")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Transactional
    void recover(@AuthenticationPrincipal Jwt jwt,@PathVariable long id,@RequestBody Recovery input) {
        String status=condition(input.condition()), reason=value(input.reason(),500,true);
        var entry=db.query("""
            SELECT e.id,e.item_id,e.location_id,e.available,e.serial,a.received_at IS NOT NULL,a.returned_at IS NOT NULL,
                   a.recovered_by,a.recovery_reason,a.return_condition
            FROM equipment_assignments a JOIN inventory_equipment e ON e.id=a.equipment_id AND e.organization_id=a.organization_id
            WHERE a.id=? AND a.organization_id=? FOR UPDATE OF a,e
            """,(r,i)->new Open(new State(r.getLong(1),r.getLong(2),r.getLong(3),r.getBoolean(4),r.getString(5)),
                r.getBoolean(6),r.getBoolean(7),r.getObject(8,Long.class),r.getString(9),r.getString(10)),
                id,org(jwt)).stream().findFirst().orElseThrow(EquipmentController::missing);
        if (entry.returned()) {
            if (java.util.Objects.equals(entry.recoveredBy(),user(jwt))
                && reason.equals(entry.recoveryReason()) && status.equals(entry.returnCondition())) return;
            throw conflict("This assignment has already been returned. Reload its history.");
        }
        db.update("""
            UPDATE equipment_assignments SET returned_at=now(),return_condition=?,recovered_by=?,recovery_reason=?
            WHERE organization_id=? AND id=?
            """,status,user(jwt),reason,org(jwt),id);
        restoreStock(jwt,entry.equipment(),status,"Recovered serial ");
        db.update("INSERT INTO audit_logs(organization_id,actor,action) VALUES (?,?,?)",
            org(jwt),jwt.getSubject(),"recover:equipment-assignment:"+id);
    }

    private static String condition(String input) {
        String status=input==null?"":input.strip().toUpperCase(Locale.ROOT);
        if (!List.of("GOOD","WORN","DAMAGED").contains(status))
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"Select a valid condition.");
        return status;
    }

    private void restoreStock(Jwt jwt,State e,String status,String label) {
        boolean usable=!status.equals("DAMAGED");
        db.update("UPDATE inventory_equipment SET available=?,condition=? WHERE id=? AND organization_id=?",usable,status,e.id(),org(jwt));
        if (usable) stock(jwt,e.item(),e.location(),1,"EQUIPMENT_IN",label+e.serial());
    }

    @GetMapping({"/api/phone/equipment/{id}/evidence/{stage}","/api/admin/equipment/{id}/evidence/{stage}"})
    ResponseEntity<byte[]> evidence(@AuthenticationPrincipal Jwt jwt,@PathVariable long id,@PathVariable String stage) {
        String column=switch(stage) { case "receipt" -> "receipt_photo"; case "return" -> "return_photo"; default -> throw missing(); };
        boolean admin="ADMIN".equals(jwt.getClaimAsString("role"));
        return db.query("SELECT "+column+" FROM equipment_assignments WHERE id=? AND organization_id=? AND "+column+" IS NOT NULL"
            +(admin?"":" AND driver_id=?"),r->{
                if (!r.next()) throw missing();
                return ResponseEntity.ok().contentType(MediaType.IMAGE_JPEG).cacheControl(CacheControl.noStore())
                    .header("X-Content-Type-Options","nosniff").body(r.getBytes(1));
            },admin?new Object[]{id,org(jwt)}:new Object[]{id,org(jwt),user(jwt)});
    }

    private static void require(Long id) {
        if (id==null || id<=0) throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"Select a valid record.");
    }

    private void stock(Jwt jwt,long item,long location,int delta,String kind,String reason) {
        db.queryForObject("SELECT inventory_change(?,?,?,?,?,?,?)",java.math.BigDecimal.class,
            org(jwt),item,location,java.math.BigDecimal.valueOf(delta),kind,Long.toString(user(jwt)),reason);
    }
}
