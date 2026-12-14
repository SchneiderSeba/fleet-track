package ie.fleettrack;

import java.util.List;
import java.util.Map;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/admin")
class Administration {
    private final JdbcTemplate db;
    private final BCryptPasswordEncoder passwords;
    private final Tracking tracking;

    Administration(JdbcTemplate db, BCryptPasswordEncoder passwords, Tracking tracking) {
        this.db = db;
        this.passwords = passwords;
        this.tracking = tracking;
    }

    private enum Resource {
        FLEETS, DRIVERS, VEHICLES, USERS, DEVICES;

        static Resource parse(String path) {
            try { return valueOf(path.toUpperCase(java.util.Locale.ROOT)); }
            catch (IllegalArgumentException error) { throw new ResponseStatusException(HttpStatus.NOT_FOUND); }
        }

        String table() { return name().toLowerCase(java.util.Locale.ROOT); }
    }

    record Asset(String id, String name, String fleetId, String driverId, String email,
                 String password, String role, String vehicleId) {}

    @GetMapping("/{type}")
    List<Map<String,Object>> list(@AuthenticationPrincipal Jwt jwt, @PathVariable String type) {
        Tracking.requireAdmin(jwt);
        Resource resource = Resource.parse(type);
        String columns = switch (resource) {
            case VEHICLES -> "id,name,fleet_id,driver_id";
            case USERS -> "id,email,role";
            case DEVICES -> "id,vehicle_id";
            case FLEETS, DRIVERS -> "id,name";
        };
        return db.queryForList("SELECT " + columns + " FROM " + resource.table() +
            " WHERE organization_id=? ORDER BY id", jwt.getClaimAsString("org"));
    }

    @PutMapping("/{type}/{id}")
    @Transactional
    void save(@AuthenticationPrincipal Jwt jwt, @PathVariable String type, @PathVariable String id,
        @RequestBody Asset asset) {
        Tracking.requireAdmin(jwt);
        if (!id.matches("[A-Za-z0-9][A-Za-z0-9_-]{0,79}")) throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        Resource resource = Resource.parse(type);
        String org = jwt.getClaimAsString("org");
        try {
            switch (resource) {
                case FLEETS, DRIVERS -> db.update("INSERT INTO " + resource.table() +
                    " (organization_id,id,name) VALUES (?,?,?) ON CONFLICT(organization_id,id) DO UPDATE SET name=excluded.name",
                    org, id, label(asset.name()));
                case VEHICLES -> db.update("""
                    INSERT INTO vehicles VALUES (?,?,?,?,?) ON CONFLICT(organization_id,id) DO UPDATE
                    SET name=excluded.name,fleet_id=excluded.fleet_id,driver_id=excluded.driver_id
                    """, org,id,label(asset.name()), optional(asset.fleetId()),optional(asset.driverId()));
                case DEVICES -> {
                    if (asset.vehicleId() == null || asset.vehicleId().isBlank()) {
                        throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Vehicle is required");
                    }
                    int count = db.update("""
                        INSERT INTO devices VALUES (?,?,?) ON CONFLICT(id) DO UPDATE SET vehicle_id=excluded.vehicle_id
                        WHERE devices.organization_id=excluded.organization_id
                        AND (devices.vehicle_id=excluded.vehicle_id OR NOT EXISTS
                          (SELECT 1 FROM gps_positions WHERE device_id=devices.id))
                        """, id,org,asset.vehicleId());
                    if (count == 0) throw new ResponseStatusException(HttpStatus.CONFLICT);
                }
                case USERS -> saveUser(jwt, id, asset);
            }
        } catch (DataIntegrityViolationException conflict) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "The resource is in use or the association is invalid", conflict);
        }
        tracking.audit(jwt, "save:" + resource.table() + ":" + id);
    }

    private void saveUser(Jwt jwt, String id, Asset user) {
        if (user.email() == null || !user.email().matches("[^@\\s]+@[^@\\s]+") || user.email().length() > 254
            || user.role() == null || !List.of("ADMIN","OPERATOR","DRIVER").contains(user.role())) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        }
        String org = jwt.getClaimAsString("org");
        String email = user.email().toLowerCase(java.util.Locale.ROOT);
        String hash = null;
        if (user.password() != null && !user.password().isBlank()) {
            int bytes = user.password().getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
            if (bytes < 10 || bytes > 72) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Password needs 10–72 UTF-8 bytes");
            hash = passwords.encode(user.password());
        }
        if ("new".equals(id)) {
            if (hash == null) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Password is required");
            db.update("INSERT INTO users(organization_id,email,password_hash,role) VALUES (?,?,?,?)", org,email,hash,user.role());
            return;
        }
        long userId = numericId(id);
        int changed = db.update("""
            UPDATE users SET email=?,password_hash=COALESCE(?,password_hash),role=?
            WHERE organization_id=? AND id=? AND (email<>? OR (?='ADMIN' AND email=?))
            """, email,hash,user.role(),org,userId,jwt.getSubject(),user.role(),email);
        if (changed == 0) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
    }

    @DeleteMapping("/{type}/{id}")
    @Transactional
    void delete(@AuthenticationPrincipal Jwt jwt, @PathVariable String type, @PathVariable String id) {
        Tracking.requireAdmin(jwt);
        Resource resource = Resource.parse(type);
        String org = jwt.getClaimAsString("org");
        try {
            int changed = resource == Resource.USERS
                ? db.update("DELETE FROM users WHERE organization_id=? AND id=? AND email<>?", org,numericId(id),jwt.getSubject())
                : db.update("DELETE FROM " + resource.table() + " WHERE organization_id=? AND id=?", org,id);
            if (changed == 0) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        } catch (DataIntegrityViolationException conflict) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "This resource is in use", conflict);
        }
        tracking.audit(jwt, "delete:" + resource.table() + ":" + id);
    }

    private static long numericId(String id) {
        try { return Long.parseLong(id); }
        catch (NumberFormatException invalid) { throw new ResponseStatusException(HttpStatus.BAD_REQUEST); }
    }

    private static String label(String value) {
        if (value == null || value.isBlank() || value.length() > 100) throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        return value.trim();
    }

    private static String optional(String value) { return value == null || value.isBlank() ? null : value; }
}
