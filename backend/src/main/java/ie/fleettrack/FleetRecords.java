package ie.fleettrack;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.CacheControl;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api")
class FleetRecords {
    private static final long FILE_LIMIT = 4L * 1024 * 1024;
    private static final String RECORD_COLUMNS = "id,kind,title,reference,expires_on,file_name";
    private final JdbcTemplate db;
    private final Tracking tracking;

    FleetRecords(JdbcTemplate db, Tracking tracking) {
        this.db = db;
        this.tracking = tracking;
    }

    record Profile(String employeeNumber, String phone, String jobTitle, LocalDate employmentStart) {}
    record RecordForm(String kind, String title, String reference, LocalDate expiresOn) {}
    record Subject(Long userId, String vehicleId) {
        String column() { return userId == null ? "vehicle_id" : "user_id"; }
        Object value() { return userId == null ? vehicleId : userId; }
    }

    @GetMapping("/admin/employee-profiles/{id}")
    ResponseEntity<Map<String,Object>> employee(@AuthenticationPrincipal Jwt jwt, @PathVariable long id) {
        return privateBody(employeeProfile(org(jwt), id));
    }

    @PutMapping("/admin/employee-profiles/{id}")
    @Transactional
    void saveEmployee(@AuthenticationPrincipal Jwt jwt, @PathVariable long id, @RequestBody Profile body) {
        String org = org(jwt);
        checkSubject(org, new Subject(id, null), true);
        try {
            db.update("""
                INSERT INTO employee_profiles(organization_id,user_id,employee_number,phone,job_title,employment_start)
                VALUES (?,?,?,?,?,?) ON CONFLICT(organization_id,user_id) DO UPDATE SET
                employee_number=excluded.employee_number,phone=excluded.phone,job_title=excluded.job_title,
                employment_start=excluded.employment_start
                """, org,id,optional(body.employeeNumber(),80),optional(body.phone(),40),
                optional(body.jobTitle(),100),body.employmentStart());
        } catch (DataIntegrityViolationException conflict) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "That employee number is already in use");
        }
        tracking.audit(jwt, "save:employee-profile:" + id);
    }

    @GetMapping("/phone/my-profile")
    ResponseEntity<DriverProfile> myProfile(@AuthenticationPrincipal Jwt jwt) {
        String org = org(jwt);
        long id = uid(jwt);
        var vehicles = db.queryForList("""
            SELECT v.id,v.name,v.registration,v.make,v.model,f.name AS fleet_name,coalesce(l.device_id,d.id) AS device_id,
              fleet_device_label(coalesce(l.device_id,d.id)) AS device_name
            FROM vehicles v LEFT JOIN fleets f ON f.organization_id=v.organization_id AND f.id=v.fleet_id
            LEFT JOIN devices d ON d.organization_id=v.organization_id AND d.vehicle_id=v.id
            LEFT JOIN phone_vehicle_links l ON l.organization_id=v.organization_id AND l.vehicle_id=v.id AND l.unlinked_at IS NULL
            WHERE v.organization_id=? AND v.driver_user_id=? ORDER BY v.id
            """, org,id);
        var assigned = vehicles.stream().map(vehicle ->
            new AssignedVehicle(vehicle, db.queryForList("""
                SELECT r.id,r.kind,r.title,r.reference,r.expires_on
                FROM fleet_records r JOIN vehicles v ON v.organization_id=r.organization_id AND v.id=r.vehicle_id
                WHERE r.organization_id=? AND r.vehicle_id=? AND v.driver_user_id=?
                AND r.kind='PERMIT' ORDER BY r.expires_on NULLS LAST,r.title,r.id
                """,org,vehicle.get("id"),id))).toList();
        return privateBody(new DriverProfile(employeeProfile(org,id), records(org,new Subject(id,null)),assigned));
    }

    record AssignedVehicle(Map<String,Object> vehicle, List<Map<String,Object>> permits) {}
    record DriverProfile(Map<String,Object> employee, List<Map<String,Object>> records, List<AssignedVehicle> vehicles) {}

    @GetMapping("/admin/fleet-records/{scope}/{owner}")
    ResponseEntity<List<Map<String,Object>>> list(@AuthenticationPrincipal Jwt jwt, @PathVariable String scope,
                                                  @PathVariable String owner) {
        var subject = subject(scope,owner);
        checkSubject(org(jwt),subject,false);
        return privateBody(records(org(jwt),subject));
    }

    @PutMapping(value="/admin/fleet-records/{scope}/{owner}/{id}", consumes=MediaType.MULTIPART_FORM_DATA_VALUE)
    @Transactional
    void save(@AuthenticationPrincipal Jwt jwt, @PathVariable String scope, @PathVariable String owner,
              @PathVariable UUID id, @RequestPart("record") RecordForm form,
              @RequestPart(value="file",required=false) MultipartFile file) throws IOException {
        var subject = subject(scope,owner);
        String org = org(jwt);
        db.queryForList("SELECT id FROM organizations WHERE id=? FOR NO KEY UPDATE",String.class,org);
        checkSubject(org,subject,true);
        String kind = form.kind();
        if (kind == null || !List.of("LICENSE","PERMIT","DOCUMENT").contains(kind)
            || ("LICENSE".equals(kind) && subject.userId() == null)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid record type");
        }
        String title = optional(form.title(),120);
        if (title == null) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "A title is required");
        String filename = null;
        byte[] bytes = null;
        if (file != null) {
            if (file.getSize() > FILE_LIMIT) throw new ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE);
            bytes = file.getBytes();
            filename = safeFilename(file.getOriginalFilename(),bytes);
        }
        int changed = db.update("""
            INSERT INTO fleet_records(organization_id,id,user_id,vehicle_id,kind,title,reference,expires_on,file_name,file_data)
            VALUES (?,?,?,?,?,?,?,?,?,?) ON CONFLICT(organization_id,id) DO UPDATE SET
            kind=excluded.kind,title=excluded.title,reference=excluded.reference,expires_on=excluded.expires_on,
            file_name=COALESCE(excluded.file_name,fleet_records.file_name),
            file_data=COALESCE(excluded.file_data,fleet_records.file_data)
            WHERE fleet_records.user_id IS NOT DISTINCT FROM excluded.user_id
            AND fleet_records.vehicle_id IS NOT DISTINCT FROM excluded.vehicle_id
            """, org,id,subject.userId(),subject.vehicleId(),kind,title,optional(form.reference(),100),
            form.expiresOn(),filename,bytes);
        if (changed == 0) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        tracking.audit(jwt,"save:fleet-record:" + id);
    }

    @DeleteMapping("/admin/fleet-records/{scope}/{owner}/{id}")
    @Transactional
    void delete(@AuthenticationPrincipal Jwt jwt, @PathVariable String scope, @PathVariable String owner,
                @PathVariable UUID id) {
        var subject = subject(scope,owner);
        db.queryForList("SELECT id FROM organizations WHERE id=? FOR NO KEY UPDATE",String.class,org(jwt));
        int changed = db.update("DELETE FROM fleet_records WHERE organization_id=? AND id=? AND " + subject.column() + "=?",
            org(jwt),id,subject.value());
        if (changed == 0) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        tracking.audit(jwt,"delete:fleet-record:" + id);
    }

    @GetMapping("/admin/fleet-records/{scope}/{owner}/{id}/file")
    ResponseEntity<byte[]> adminFile(@AuthenticationPrincipal Jwt jwt, @PathVariable String scope,
                                    @PathVariable String owner, @PathVariable UUID id) {
        return attachment(org(jwt),subject(scope,owner),id);
    }

    @GetMapping("/phone/my-profile/records/{id}/file")
    ResponseEntity<byte[]> ownFile(@AuthenticationPrincipal Jwt jwt,@PathVariable UUID id) {
        return attachment(org(jwt),new Subject(uid(jwt),null),id);
    }

    private Map<String,Object> employeeProfile(String org,long id) {
        return db.queryForList("""
            SELECT u.id,u.name,u.email,p.employee_number,p.phone,p.job_title,p.employment_start
            FROM users u LEFT JOIN employee_profiles p ON p.organization_id=u.organization_id AND p.user_id=u.id
            WHERE u.organization_id=? AND u.id=? AND u.role='DRIVER'
            """,org,id).stream().findFirst().orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
    }

    private List<Map<String,Object>> records(String org,Subject subject) {
        return db.queryForList("SELECT " + RECORD_COLUMNS + " FROM fleet_records WHERE organization_id=? AND "
            + subject.column() + "=? ORDER BY expires_on NULLS LAST,title,id",org,subject.value());
    }

    private ResponseEntity<byte[]> attachment(String org,Subject subject,UUID id) {
        var file = db.queryForList("SELECT file_name,file_data FROM fleet_records WHERE organization_id=? AND id=? AND "
            + subject.column() + "=? AND file_data IS NOT NULL",org,id,subject.value())
            .stream().findFirst().orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).contentType(MediaType.APPLICATION_OCTET_STREAM)
            .header(HttpHeaders.CONTENT_DISPOSITION,ContentDisposition.attachment()
                .filename((String)file.get("file_name"),StandardCharsets.UTF_8).build().toString())
            .body((byte[])file.get("file_data"));
    }

    private void checkSubject(String org,Subject subject,boolean lock) {
        String sql = subject.userId() == null ? "SELECT id FROM vehicles WHERE organization_id=? AND id=?"
            : "SELECT id FROM users WHERE organization_id=? AND id=? AND role='DRIVER'";
        if (db.queryForList(sql + (lock ? " FOR SHARE" : ""),org,subject.value()).isEmpty()) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        }
    }

    private static Subject subject(String scope,String owner) {
        if ("vehicles".equals(scope)) return new Subject(null,owner);
        if ("employees".equals(scope)) {
            try { return new Subject(Long.valueOf(owner),null); }
            catch (NumberFormatException invalid) { throw new ResponseStatusException(HttpStatus.BAD_REQUEST); }
        }
        throw new ResponseStatusException(HttpStatus.NOT_FOUND);
    }

    static String optional(String value,int limit) {
        if (value == null || value.isBlank()) return null;
        String cleaned = value.strip();
        if (cleaned.length() > limit || cleaned.chars().anyMatch(Character::isISOControl)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "An input exceeds its limit or contains control characters");
        }
        return cleaned;
    }

    static String safeFilename(String original,byte[] content) {
        String signature = new String(content,0,Math.min(8,content.length),StandardCharsets.ISO_8859_1);
        String extension;
        if (signature.startsWith("%PDF-")) extension = ".pdf";
        else if (signature.startsWith("\u00FF\u00D8\u00FF")) extension = ".jpg";
        else if (signature.equals("\u0089PNG\r\n\u001a\n")) extension = ".png";
        else throw new ResponseStatusException(HttpStatus.UNSUPPORTED_MEDIA_TYPE, "Use a PDF, PNG or JPEG file");
        String name = original == null ? "document" : original.replace('\\','/');
        name = name.substring(name.lastIndexOf('/') + 1).replaceFirst("\\.[^.]*$","")
            .replaceAll("[^A-Za-z0-9._ -]","_").replaceFirst("^[. ]+","").strip();
        if (name.isBlank()) name = "document";
        return name.substring(0,Math.min(160,name.length())) + extension.toLowerCase(Locale.ROOT);
    }

    private static String org(Jwt jwt) { return jwt.getClaimAsString("org"); }
    private static long uid(Jwt jwt) { return ((Number)jwt.getClaims().get("uid")).longValue(); }
    private static <T> ResponseEntity<T> privateBody(T body) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(body);
    }
}
