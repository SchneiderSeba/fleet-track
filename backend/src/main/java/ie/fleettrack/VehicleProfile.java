package ie.fleettrack;

import java.math.BigDecimal;
import java.time.*;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/admin/vehicles/{vehicle}/profile")
class VehicleProfile {
    private static final BigDecimal MAX_KM = new BigDecimal("999999999.999");
    private static final int PAGE_SIZE=25;
    private final JdbcTemplate db;
    private final Tracking tracking;
    private final VehicleDistance distance;
    VehicleProfile(JdbcTemplate db,Tracking tracking,VehicleDistance distance) {
        this.db=db; this.tracking=tracking; this.distance=distance;
    }

    record Technical(Integer modelYear,String vin,String fuelType,String transmission,String engine,
                     BigDecimal consumptionLph,String notes,Integer revision) {}
    record Vehicle(String id,String name,String registration,String make,String model,String fleetName,
                   String driverName,UUID cardPhotoRevision) {}
    record OdometerInput(LocalDate readingOn,BigDecimal kilometres,String note) {}
    record Odometer(UUID id,LocalDate readingOn,BigDecimal kilometres,String note,long actorId,OffsetDateTime recordedAt) {}
    record PartInput(LocalDate installedOn,String name,String reference,BigDecimal quantity,String unit,String notes) {}
    record Part(UUID id,LocalDate installedOn,String name,String reference,BigDecimal quantity,String unit,String notes,
                long actorId,OffsetDateTime recordedAt) {}
    record PlanInput(Integer revision,String title,Integer intervalDays,BigDecimal intervalKm,
                     LocalDate nextDueOn,BigDecimal nextDueKm,Boolean active) {}
    record Plan(UUID id,int revision,String title,Integer intervalDays,BigDecimal intervalKm,LocalDate nextDueOn,
                BigDecimal nextDueKm,boolean active,String status) {}
    record CompletionInput(Integer revision,LocalDate completedOn,String note,UUID odometerReadingId) {}
    record Completion(UUID id,UUID planId,int planRevision,String title,LocalDate completedOn,
                      BigDecimal odometerKm,String note,long actorId,OffsetDateTime recordedAt,UUID odometerReadingId) {}
    record Profile(Vehicle vehicle,Technical technical,Odometer currentOdometer,LocalDate today,List<Plan> plans) {}
    record Page<T>(List<T> rows,boolean hasNext,int page) {}

    private String org(Jwt jwt) { Tracking.requireAdmin(jwt); return jwt.getClaimAsString("org"); }
    private long user(Jwt jwt) { return ((Number)jwt.getClaims().get("uid")).longValue(); }
    private static LocalDate today() { return LocalDate.now(VehicleDistance.ZONE); }
    private static ResponseStatusException missing() { return new ResponseStatusException(HttpStatus.NOT_FOUND); }
    private static ResponseStatusException bad(String reason) { return new ResponseStatusException(HttpStatus.BAD_REQUEST,reason); }
    private static ResponseStatusException conflict(String reason) { return new ResponseStatusException(HttpStatus.CONFLICT,reason); }

    private Vehicle vehicle(String org,String id,boolean lock) {
        return db.query("""
            SELECT v.id,v.name,v.registration,v.make,v.model,f.name AS fleet_name,
                   coalesce(u.name,u.email) AS driver_name,v.card_photo_revision
            FROM vehicles v LEFT JOIN fleets f ON f.organization_id=v.organization_id AND f.id=v.fleet_id
            LEFT JOIN users u ON u.organization_id=v.organization_id AND u.id=v.driver_user_id
            WHERE v.organization_id=? AND v.id=?
            """+(lock?" FOR UPDATE OF v":""),
            (r,i)->new Vehicle(r.getString(1),r.getString(2),r.getString(3),r.getString(4),r.getString(5),
                r.getString(6),r.getString(7),r.getObject(8,UUID.class)),org,id).stream().findFirst().orElseThrow(VehicleProfile::missing);
    }

    private Technical technical(String org,String v) {
        return db.query("""
            SELECT model_year,vin,fuel_type,transmission,engine,consumption_lph,notes,revision
            FROM vehicle_technical_profiles WHERE organization_id=? AND vehicle_id=?
            """,(r,i)->new Technical(r.getObject(1,Integer.class),r.getString(2),r.getString(3),r.getString(4),
                r.getString(5),r.getBigDecimal(6),r.getString(7),r.getInt(8)),org,v)
            .stream().findFirst().orElse(new Technical(null,null,null,null,null,null,null,0));
    }

    private static Odometer odometer(java.sql.ResultSet r,int i) throws java.sql.SQLException {
        return new Odometer(r.getObject("id",UUID.class),r.getObject("reading_on",LocalDate.class),
            r.getBigDecimal("kilometres"),r.getString("note"),r.getLong("recorded_by"),r.getObject("recorded_at",OffsetDateTime.class));
    }

    private Odometer latest(String org,String v) {
        return db.query("""
            SELECT * FROM vehicle_odometer_readings WHERE organization_id=? AND vehicle_id=?
            ORDER BY reading_on DESC,kilometres DESC,recorded_at DESC,id LIMIT 1
            """,VehicleProfile::odometer,org,v).stream().findFirst().orElse(null);
    }

    @GetMapping
    @Transactional(readOnly=true,isolation=Isolation.REPEATABLE_READ)
    Profile profile(@AuthenticationPrincipal Jwt jwt,@PathVariable String vehicle) {
        String org=org(jwt); Vehicle basic=vehicle(org,vehicle,false); Odometer odometer=latest(org,vehicle);
        LocalDate date=today();
        List<Plan> plans=db.query("""
            SELECT * FROM vehicle_maintenance_plans WHERE organization_id=? AND vehicle_id=? ORDER BY active DESC,title,id
            """,(r,i)->plan(r,date,odometer),org,vehicle);
        return new Profile(basic,technical(org,vehicle),odometer,date,plans);
    }

    @GetMapping("/statistics")
    @Transactional(readOnly=true,isolation=Isolation.REPEATABLE_READ)
    VehicleDistance.Statistics statistics(@AuthenticationPrincipal Jwt jwt,@PathVariable String vehicle) {
        String org=org(jwt); vehicle(org,vehicle,false);
        return distance.statistics(org,vehicle,ZonedDateTime.now(VehicleDistance.ZONE));
    }

    @PutMapping("/technical")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Transactional
    void technical(@AuthenticationPrincipal Jwt jwt,@PathVariable String vehicle,@RequestBody Technical input) {
        String org=org(jwt); vehicle(org,vehicle,true);
        Integer year=input.modelYear();
        if (year!=null&&(year<1886||year>today().getYear()+1)) throw bad("Model year is out of range.");
        Technical next=new Technical(year,text(input.vin(),32,false),text(input.fuelType(),30,false),text(input.transmission(),40,false),
            text(input.engine(),80,false),decimal(input.consumptionLph(),new BigDecimal("99999.999"),true,false),
            text(input.notes(),1000,false),revision(input.revision()));
        Technical existing=technical(org,vehicle);
        if (!Objects.equals(existing.revision(),next.revision())) {
            if (existing.revision()==next.revision()+1 && Objects.equals(existing,new Technical(next.modelYear(),next.vin(),
                next.fuelType(),next.transmission(),next.engine(),next.consumptionLph(),next.notes(),existing.revision()))) return;
            throw conflict("Vehicle details were changed. Reload before editing.");
        }
        db.update("""
            INSERT INTO vehicle_technical_profiles(organization_id,vehicle_id,model_year,vin,fuel_type,transmission,engine,
              consumption_lph,notes,revision) VALUES(?,?,?,?,?,?,?,?,?,?)
            ON CONFLICT(organization_id,vehicle_id) DO UPDATE SET model_year=excluded.model_year,vin=excluded.vin,
              fuel_type=excluded.fuel_type,transmission=excluded.transmission,engine=excluded.engine,
              consumption_lph=excluded.consumption_lph,notes=excluded.notes,revision=excluded.revision
            """,org,vehicle,next.modelYear(),next.vin(),next.fuelType(),next.transmission(),next.engine(),next.consumptionLph(),
            next.notes(),next.revision()+1);
        tracking.audit(jwt,"save:vehicle-technical:"+vehicle);
    }

    @GetMapping("/odometer")
    Page<Odometer> readings(@AuthenticationPrincipal Jwt jwt,@PathVariable String vehicle,@RequestParam(defaultValue="0") int page) {
        String org=org(jwt); vehicle(org,vehicle,false);
        return page(db.query("""
            SELECT * FROM vehicle_odometer_readings WHERE organization_id=? AND vehicle_id=?
            ORDER BY reading_on DESC,kilometres DESC,recorded_at DESC,id LIMIT ? OFFSET ?
            """,VehicleProfile::odometer,org,vehicle,PAGE_SIZE+1,offset(page)),page);
    }

    @PutMapping("/odometer/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Transactional
    void reading(@AuthenticationPrincipal Jwt jwt,@PathVariable String vehicle,@PathVariable UUID id,@RequestBody OdometerInput input) {
        String org=org(jwt); vehicle(org,vehicle,true);
        LocalDate date=pastDate(input.readingOn());
        BigDecimal km=decimal(input.kilometres(),MAX_KM,false,true);
        String note=text(input.note(),300,true);
        var existing=db.query("""
            SELECT * FROM vehicle_odometer_readings WHERE organization_id=? AND id=?
            """,VehicleProfile::odometer,org,id).stream().findFirst().orElse(null);
        if (existing!=null) {
            if (!owned("vehicle_odometer_readings",org,vehicle,id)||existing.actorId()!=user(jwt)||!existing.readingOn().equals(date)
                ||existing.kilometres().compareTo(km)!=0||!existing.note().equals(note)) throw conflict("This reading ID is already used.");
            return;
        }
        Odometer latest=latest(org,vehicle);
        if (latest!=null&&(date.isBefore(latest.readingOn())||km.compareTo(latest.kilometres())<0))
            throw conflict("Odometer date and kilometres cannot go backwards.");
        db.update("""
            INSERT INTO vehicle_odometer_readings(organization_id,vehicle_id,id,reading_on,kilometres,note,recorded_by)
            VALUES(?,?,?,?,?,?,?)
            """,org,vehicle,id,date,km,note,user(jwt));
        tracking.audit(jwt,"record:vehicle-odometer:"+vehicle+":"+id);
    }

    @GetMapping("/parts")
    Page<Part> parts(@AuthenticationPrincipal Jwt jwt,@PathVariable String vehicle,@RequestParam(defaultValue="0") int page) {
        String org=org(jwt); vehicle(org,vehicle,false);
        return page(db.query("""
            SELECT * FROM vehicle_installed_parts WHERE organization_id=? AND vehicle_id=?
            ORDER BY installed_on DESC,recorded_at DESC,id LIMIT ? OFFSET ?
            """,VehicleProfile::part,org,vehicle,PAGE_SIZE+1,offset(page)),page);
    }

    private static Part part(java.sql.ResultSet r,int i) throws java.sql.SQLException {
        return new Part(r.getObject("id",UUID.class),r.getObject("installed_on",LocalDate.class),r.getString("name"),
            r.getString("reference"),r.getBigDecimal("quantity"),r.getString("unit"),r.getString("notes"),
            r.getLong("recorded_by"),r.getObject("recorded_at",OffsetDateTime.class));
    }

    @PutMapping("/parts/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Transactional
    void part(@AuthenticationPrincipal Jwt jwt,@PathVariable String vehicle,@PathVariable UUID id,@RequestBody PartInput input) {
        String org=org(jwt); vehicle(org,vehicle,true);
        LocalDate date=pastDate(input.installedOn());
        String name=text(input.name(),120,true),reference=text(input.reference(),100,false),
            unit=text(input.unit(),30,true),notes=text(input.notes(),500,false);
        BigDecimal quantity=decimal(input.quantity(),MAX_KM,true,true);
        Part existing=db.query("SELECT * FROM vehicle_installed_parts WHERE organization_id=? AND id=?",VehicleProfile::part,org,id)
            .stream().findFirst().orElse(null);
        if (existing!=null) {
            if (!owned("vehicle_installed_parts",org,vehicle,id)||existing.actorId()!=user(jwt)||!existing.installedOn().equals(date)
                ||!existing.name().equals(name)||!Objects.equals(existing.reference(),reference)||existing.quantity().compareTo(quantity)!=0
                ||!existing.unit().equals(unit)||!Objects.equals(existing.notes(),notes)) throw conflict("This installation ID is already used.");
            return;
        }
        db.update("""
            INSERT INTO vehicle_installed_parts(organization_id,vehicle_id,id,installed_on,name,reference,quantity,unit,notes,recorded_by)
            VALUES(?,?,?,?,?,?,?,?,?,?)
            """,org,vehicle,id,date,name,reference,quantity,unit,notes,user(jwt));
        tracking.audit(jwt,"record:vehicle-part:"+vehicle+":"+id);
    }

    @PutMapping("/maintenance/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Transactional
    void maintenance(@AuthenticationPrincipal Jwt jwt,@PathVariable String vehicle,@PathVariable UUID id,@RequestBody PlanInput input) {
        String org=org(jwt); vehicle(org,vehicle,true);
        String title=text(input.title(),120,true);
        Integer days=input.intervalDays();
        if (days!=null&&(days<1||days>3650)) throw bad("Service interval must be 1–3650 days.");
        BigDecimal interval=decimal(input.intervalKm(),MAX_KM,true,false),dueKm=decimal(input.nextDueKm(),MAX_KM,false,false);
        LocalDate due=input.nextDueOn();
        if (days==null&&interval==null||(days==null)!=(due==null)||(interval==null)!=(dueKm==null))
            throw bad("Set an interval and next due value for distance and/or date.");
        if (due!=null) validDate(due);
        int version=revision(input.revision());
        boolean active=!Boolean.FALSE.equals(input.active());
        Plan existing=findPlan(org,vehicle,id);
        if (existing==null) {
            if (version!=0||Boolean.TRUE.equals(db.queryForObject("SELECT EXISTS(SELECT 1 FROM vehicle_maintenance_plans WHERE organization_id=? AND id=?)",Boolean.class,org,id)))
                throw conflict("Maintenance plan is no longer available.");
            db.update("""
                INSERT INTO vehicle_maintenance_plans(organization_id,vehicle_id,id,revision,title,interval_days,interval_km,next_due_on,next_due_km,active)
                VALUES(?,?,?,1,?,?,?,?,?,?)
                """,org,vehicle,id,title,days,interval,due,dueKm,active);
        } else {
            if (existing.revision()!=version) {
                if(existing.revision()==version+1 && existing.title().equals(title)&&Objects.equals(existing.intervalDays(),days)
                    &&Objects.equals(existing.intervalKm(),interval)&&Objects.equals(existing.nextDueOn(),due)
                    &&Objects.equals(existing.nextDueKm(),dueKm)&&existing.active()==active) return;
                throw conflict("Maintenance plan changed. Reload before editing.");
            }
            db.update("""
                UPDATE vehicle_maintenance_plans SET revision=revision+1,title=?,interval_days=?,interval_km=?,next_due_on=?,next_due_km=?,active=?
                WHERE organization_id=? AND vehicle_id=? AND id=?
                """,title,days,interval,due,dueKm,active,org,vehicle,id);
        }
        tracking.audit(jwt,"save:vehicle-maintenance:"+vehicle+":"+id);
    }

    @GetMapping("/maintenance-history")
    Page<Completion> completions(@AuthenticationPrincipal Jwt jwt,@PathVariable String vehicle,@RequestParam(defaultValue="0") int page) {
        String org=org(jwt); vehicle(org,vehicle,false);
        return page(db.query("""
            SELECT * FROM vehicle_maintenance_completions WHERE organization_id=? AND vehicle_id=?
            ORDER BY completed_on DESC,recorded_at DESC,id LIMIT ? OFFSET ?
            """,VehicleProfile::completion,org,vehicle,PAGE_SIZE+1,offset(page)),page);
    }

    @PutMapping("/maintenance/{planId}/complete/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Transactional
    void complete(@AuthenticationPrincipal Jwt jwt,@PathVariable String vehicle,@PathVariable UUID planId,@PathVariable UUID id,
                  @RequestBody CompletionInput input) {
        String org=org(jwt); vehicle(org,vehicle,true);
        int version=revision(input.revision());
        String note=text(input.note(),500,true); LocalDate date=pastDate(input.completedOn());
        Completion existing=db.query("SELECT * FROM vehicle_maintenance_completions WHERE organization_id=? AND id=?",
            VehicleProfile::completion,org,id).stream().findFirst().orElse(null);
        if (existing!=null) {
            if (!owned("vehicle_maintenance_completions",org,vehicle,id)||existing.actorId()!=user(jwt)||!existing.planId().equals(planId)
                ||version!=existing.planRevision()||!date.equals(existing.completedOn())||!note.equals(existing.note())||!Objects.equals(input.odometerReadingId(),existing.odometerReadingId()))
                throw conflict("This maintenance completion ID is already used.");
            return;
        }
        Plan plan=findPlan(org,vehicle,planId);
        if (plan==null) throw missing();
        if (!plan.active()||plan.revision()!=version) throw conflict("Maintenance plan changed. Reload before recording service.");
        LocalDate last=db.queryForObject("""
            SELECT max(completed_on) FROM vehicle_maintenance_completions WHERE organization_id=? AND vehicle_id=? AND plan_id=?
            """,LocalDate.class,org,vehicle,planId);
        if (last!=null && date.isBefore(last)) throw conflict("Service date cannot precede the previous recorded service.");
        Odometer reading=db.query("""
            SELECT * FROM vehicle_odometer_readings WHERE organization_id=? AND vehicle_id=? AND reading_on=?
            ORDER BY kilometres DESC,recorded_at DESC,id LIMIT 1
            """,VehicleProfile::odometer,org,vehicle,date).stream().findFirst().orElse(null);
        if (plan.intervalKm()!=null&&(reading==null||!Objects.equals(reading.id(),input.odometerReadingId())))
            throw conflict("Confirm the odometer reading for the service date before completing a kilometre-based service.");
        if (plan.intervalKm()==null && input.odometerReadingId()!=null) throw bad("This service is date-based.");
        BigDecimal km=plan.intervalKm()==null?null:reading.kilometres();
        LocalDate nextDate=plan.intervalDays()==null?null:date.plusDays(plan.intervalDays());
        BigDecimal nextKm=km==null?null:decimal(km.add(plan.intervalKm()),MAX_KM,false,true);
        db.update("""
            INSERT INTO vehicle_maintenance_completions(organization_id,vehicle_id,id,plan_id,plan_revision,title,completed_on,
                odometer_km,note,recorded_by,odometer_reading_id) VALUES(?,?,?,?,?,?,?,?,?,?,?)
            """,org,vehicle,id,planId,version,plan.title(),date,km,note,user(jwt),input.odometerReadingId());
        db.update("""
            UPDATE vehicle_maintenance_plans SET revision=revision+1,next_due_on=?,next_due_km=?
            WHERE organization_id=? AND vehicle_id=? AND id=?
            """,nextDate,nextKm,org,vehicle,planId);
        tracking.audit(jwt,"complete:vehicle-maintenance:"+vehicle+":"+id);
    }

    private static Completion completion(java.sql.ResultSet r,int i) throws java.sql.SQLException {
        return new Completion(r.getObject("id",UUID.class),r.getObject("plan_id",UUID.class),r.getInt("plan_revision"),
            r.getString("title"),r.getObject("completed_on",LocalDate.class),r.getBigDecimal("odometer_km"),r.getString("note"),
            r.getLong("recorded_by"),r.getObject("recorded_at",OffsetDateTime.class),r.getObject("odometer_reading_id",UUID.class));
    }
    private Plan findPlan(String org,String v,UUID id) {
        return db.query("SELECT * FROM vehicle_maintenance_plans WHERE organization_id=? AND vehicle_id=? AND id=?",
            (r,index)->plan(r,today(),null),org,v,id).stream().findFirst().orElse(null);
    }
    private static Plan plan(java.sql.ResultSet r,LocalDate date,Odometer reading) throws java.sql.SQLException {
        LocalDate due=r.getObject("next_due_on",LocalDate.class);
        BigDecimal km=r.getBigDecimal("next_due_km");
        boolean active=r.getBoolean("active");
        return new Plan(r.getObject("id",UUID.class),r.getInt("revision"),r.getString("title"),r.getObject("interval_days",Integer.class),
            r.getBigDecimal("interval_km"),due,km,active,status(active,due,km,date,reading));
    }
    static String status(boolean active,LocalDate due,BigDecimal km,LocalDate today,Odometer reading) {
        if (!active) return "INACTIVE";
        int day=due==null?1:due.compareTo(today);
        Integer distance=km==null?Integer.valueOf(1):reading==null?null:Integer.valueOf(km.compareTo(reading.kilometres()));
        if (day<0||distance!=null&&distance<0) return "OVERDUE";
        if (day==0||distance!=null&&distance==0) return "DUE";
        // An older odometer reading below the threshold is not proof the vehicle is still below it.
        if (km!=null&&(reading==null||!reading.readingOn().equals(today))) return "UNKNOWN";
        return "UPCOMING";
    }
    @ExceptionHandler(org.springframework.dao.DuplicateKeyException.class)
    @ResponseStatus(HttpStatus.CONFLICT)
    void duplicate() { /* Concurrent use of an existing operation ID rolls back this request. */ }
    private boolean owned(String table,String org,String vehicle,UUID id) {
        // table names are private compile-time literals at each caller.
        return Boolean.TRUE.equals(db.queryForObject("SELECT EXISTS(SELECT 1 FROM "+table+" WHERE organization_id=? AND vehicle_id=? AND id=?)",
            Boolean.class,org,vehicle,id));
    }
    private static String text(String value,int max,boolean required) {
        if (value==null||value.isBlank()) { if(required) throw bad("A required field is missing."); return null; }
        String v=value.strip(); if(v.length()>max) throw bad("Field is too long."); return v;
    }
    private static BigDecimal decimal(BigDecimal value,BigDecimal max,boolean positive,boolean required) {
        if(value==null) { if(required) throw bad("A numeric value is required."); return null; }
        if(value.signum()<0||positive&&value.signum()==0||value.compareTo(max)>0||value.stripTrailingZeros().scale()>3)
            throw bad("Use a "+(positive?"positive":"non-negative")+" value in range, with up to 3 decimals.");
        return value.setScale(3);
    }
    private static int revision(Integer value) {
        if(value==null||value<0||value==Integer.MAX_VALUE) throw bad("A valid revision is required.");
        return value;
    }
    private static LocalDate validDate(LocalDate date) {
        if(date==null||date.getYear()<1900||date.getYear()>9999) throw bad("Date is out of range.");
        return date;
    }
    private static LocalDate pastDate(LocalDate date) {
        validDate(date); if(date.isAfter(today())) throw bad("Date cannot be in the future."); return date;
    }
    private static long offset(int page) {
        if(page<0||page>100000) throw bad("Invalid page.");
        return (long)page*PAGE_SIZE;
    }
    private static <T> Page<T> page(List<T> rows,int page) { return new Page<>(rows.subList(0,Math.min(PAGE_SIZE,rows.size())),rows.size()>PAGE_SIZE,page); }
}
