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
    private final FleetAccountPolicy policy;
    private final TelemetryInbox inbox;

    Administration(JdbcTemplate db, BCryptPasswordEncoder passwords, Tracking tracking, FleetAccountPolicy policy, TelemetryInbox inbox) {
        this.db = db;
        this.passwords = passwords;
        this.tracking = tracking;
        this.policy = policy;
        this.inbox = inbox;
    }

    @GetMapping("/telemetry/diagnostics")
    List<TelemetryInbox.Diagnostic> telemetryDiagnostics(@AuthenticationPrincipal Jwt jwt) {
        Tracking.requireAdmin(jwt);
        return inbox.diagnostics(jwt.getClaimAsString("org"));
    }

    private enum Resource {
        FLEETS, VEHICLES, USERS, DEVICES;

        static Resource parse(String path) {
            try { return valueOf(path.toUpperCase(java.util.Locale.ROOT)); }
            catch (IllegalArgumentException error) { throw new ResponseStatusException(HttpStatus.NOT_FOUND); }
        }

        String table() { return name().toLowerCase(java.util.Locale.ROOT); }
    }

    record Asset(String id, String name, String fleetId, Long driverUserId, String email,
                 String password, String role, String vehicleId, Boolean enabled,
                 String registration, String make, String model, Integer accountRevision) {}

    @GetMapping({"/drivers", "/trip-drivers"})
    List<Map<String,Object>> drivers(@AuthenticationPrincipal Jwt jwt) {
        return db.queryForList("""
            SELECT id,name,email FROM users WHERE organization_id=? AND role='DRIVER' AND enabled
            ORDER BY coalesce(name,email),id
            """, jwt.getClaimAsString("org"));
    }

    @GetMapping("/{type}")
    List<Map<String,Object>> list(@AuthenticationPrincipal Jwt jwt, @PathVariable String type) {
        Tracking.requireAdmin(jwt);
        Resource resource = Resource.parse(type);
        if (resource == Resource.DEVICES) return db.queryForList("""
            SELECT d.id,fleet_device_label(d.id) AS name,v.id AS vehicle_id,v.name AS vehicle_name,
              l.device_id IS NOT NULL AS automatic_link,d.card_photo_revision,
              (d.id<>fleet_device_label(d.id) AND d.id=d.vehicle_id) OR t.device_id IS NOT NULL AS phone_tracker,
              t.revoked_at AS tracker_revoked_at
            FROM devices d LEFT JOIN phone_vehicle_links l ON l.device_id=d.id AND l.unlinked_at IS NULL
            LEFT JOIN phone_trackers t ON t.device_id=d.id AND t.organization_id=d.organization_id
            JOIN vehicles v ON v.organization_id=d.organization_id AND v.id=coalesce(l.vehicle_id,d.vehicle_id)
            WHERE d.organization_id=? ORDER BY name,d.id
            """,jwt.getClaimAsString("org"));
        String columns = switch (resource) {
            case VEHICLES -> """
                id,name,fleet_id,driver_user_id,registration,make,model,
                (SELECT name FROM legacy_driver_directory d
                 WHERE d.organization_id=vehicles.organization_id AND d.id=vehicles.legacy_driver_id) AS legacy_driver_name
                """;
            case USERS -> "id,name,email,role,enabled,account_revision";
            case DEVICES -> "id,vehicle_id";
            case FLEETS -> "id,name";
        };
        return db.queryForList("SELECT " + columns + ",card_photo_revision FROM " + resource.table() +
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
        PhoneVehicleLinks.lock(db,org);
        if ((resource == Resource.DEVICES || resource == Resource.VEHICLES) && id.matches("sim-[0-9]{3}")
            && !Boolean.TRUE.equals(db.queryForObject("SELECT EXISTS (SELECT 1 FROM " + resource.table() +
                " WHERE organization_id=? AND id=?)",Boolean.class,org,id))) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,"This ID is reserved for the simulator");
        }
        try {
            switch (resource) {
                case FLEETS -> db.update("INSERT INTO " + resource.table() +
                    " (organization_id,id,name) VALUES (?,?,?) ON CONFLICT(organization_id,id) DO UPDATE SET name=excluded.name",
                    org, id, label(asset.name()));
                case VEHICLES -> {
                    if (asset.driverUserId() != null) {
                        // The organization lock also serializes account disablement; row locking
                        // protects this check through commit even against a direct account update.
                        var driver = db.queryForList("""
                            SELECT enabled FROM users WHERE organization_id=? AND id=? AND role='DRIVER' FOR SHARE
                            """, Boolean.class,org,asset.driverUserId());
                        if (driver.isEmpty()) {
                            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Choose a driver account from this organization");
                        }
                        // Preserving an existing disabled driver's assignment is allowed for
                        // vehicle metadata edits. A new or changed assignment must be active.
                        if (!driver.getFirst() && !Boolean.TRUE.equals(db.queryForObject("""
                            SELECT EXISTS (SELECT 1 FROM vehicles WHERE organization_id=? AND id=? AND driver_user_id=?)
                            """, Boolean.class,org,id,asset.driverUserId()))) {
                            throw new ResponseStatusException(HttpStatus.CONFLICT,
                                "Driver is no longer active. Choose an active driver or Unassigned.");
                        }
                    }
                    db.update("""
                        INSERT INTO vehicles(organization_id,id,name,fleet_id,driver_user_id,registration,make,model)
                        VALUES (?,?,?,?,?,?,?,?) ON CONFLICT(organization_id,id) DO UPDATE
                        SET name=excluded.name,fleet_id=excluded.fleet_id,driver_user_id=excluded.driver_user_id,
                            registration=excluded.registration,make=excluded.make,model=excluded.model
                        """, org,id,label(asset.name()),optional(asset.fleetId()),asset.driverUserId(),
                        registration(asset.registration()),FleetRecords.optional(asset.make(),80),FleetRecords.optional(asset.model(),80));
                }
                case DEVICES -> {
                    if (id.matches("phone-[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}")) {
                        throw new ResponseStatusException(HttpStatus.CONFLICT,"Driver GPS manages this tracker");
                    }
                    var automatic = db.queryForList("""
                        SELECT vehicle_id FROM phone_vehicle_links
                        WHERE organization_id=? AND device_id=? AND unlinked_at IS NULL
                        """,String.class,org,id);
                    if (!automatic.isEmpty()) {
                        if (automatic.getFirst().equals(asset.vehicleId())) return;
                        throw new ResponseStatusException(HttpStatus.CONFLICT,
                            "Update the driver's vehicle assignment before moving this linked phone");
                    }
                    if (asset.vehicleId() == null || asset.vehicleId().isBlank()) {
                        throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Vehicle is required");
                    }
                    if (Boolean.TRUE.equals(db.queryForObject("""
                        SELECT EXISTS(SELECT 1 FROM phone_vehicle_links
                          WHERE organization_id=? AND vehicle_id=? AND unlinked_at IS NULL)
                        """,Boolean.class,org,asset.vehicleId()))) {
                        throw new ResponseStatusException(HttpStatus.CONFLICT,"This vehicle already has a linked phone");
                    }
                    int count = db.update("""
                        INSERT INTO devices VALUES (?,?,?) ON CONFLICT(id) DO UPDATE SET vehicle_id=excluded.vehicle_id
                        WHERE devices.organization_id=excluded.organization_id
                        AND (devices.vehicle_id=excluded.vehicle_id OR NOT EXISTS
                          (SELECT 1 FROM gps_positions WHERE device_id=devices.id))
                        """, id,org,asset.vehicleId());
                    if (count == 0) throw new ResponseStatusException(HttpStatus.CONFLICT, "A device with recorded GPS cannot be moved manually");
                }
                case USERS -> saveUser(jwt, id, asset);
            }
        } catch (DataIntegrityViolationException conflict) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "The resource is in use or the association is invalid", conflict);
        }
        if (resource == Resource.USERS || resource == Resource.VEHICLES) PhoneVehicleLinks.closeChangedAssignments(db,org);
        tracking.audit(jwt, "save:" + resource.table() + ":" + id);
    }

    private void saveUser(Jwt jwt, String id, Asset user) {
        if (user.email() == null || !user.email().matches("[^@\\s]+@[^@\\s]+") || user.email().length() > 254
            || user.role() == null || !List.of("ADMIN","DRIVER").contains(user.role())) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        }
        String org = jwt.getClaimAsString("org");
        String email = user.email().toLowerCase(java.util.Locale.ROOT);
        // Existing demo rows can still be deactivated or renamed; no new reserved
        // account can be created or re-enabled in production.
        if (!policy.accountAllowed(email) && ("new".equals(id) || !Boolean.FALSE.equals(user.enabled()))) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Demo accounts cannot be enabled in production");
        }
        String name = user.name() == null ? null : user.name().isBlank() ? "" : label(user.name());
        String hash = null;
        if (user.password() != null && !user.password().isBlank()) {
            int bytes = user.password().getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
            if (bytes < 10 || bytes > 72) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Password needs 10–72 UTF-8 bytes");
            if (!policy.passwordAllowed(user.password())) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Choose a non-example password");
            }
            hash = passwords.encode(user.password());
        }
        if ("new".equals(id)) {
            if (hash == null) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Password is required");
            db.update("INSERT INTO users(organization_id,email,password_hash,role,name,enabled) VALUES (?,?,?,?,?,?)",
                org,email,hash,user.role(),name, !Boolean.FALSE.equals(user.enabled()));
            return;
        }
        long userId = numericId(id);
        // Lock and compare the version of the row the editor originally loaded,
        // not the latest list or session token. No account change on conflict.
        var existing = db.queryForList("SELECT role,account_revision FROM users WHERE organization_id=? AND id=? FOR UPDATE",
            org,userId);
        if (existing.isEmpty()) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        if (user.accountRevision() == null || user.accountRevision() < 0) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "An account revision is required. Refresh the user list.");
        }
        if (!user.accountRevision().equals(existing.getFirst().get("account_revision"))) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "This account changed since you opened it. Refresh and review before saving.");
        }
        if ("DRIVER".equals(existing.getFirst().get("role")) && "ADMIN".equals(user.role()) && Boolean.TRUE.equals(db.queryForObject("""
            SELECT EXISTS (SELECT 1 FROM vehicles WHERE organization_id=? AND driver_user_id=?)
                OR EXISTS (SELECT 1 FROM trips WHERE organization_id=? AND driver_user_id=? AND arrived_at IS NULL AND cancelled_at IS NULL AND interrupted_at IS NULL)
                OR EXISTS (SELECT 1 FROM work_shifts WHERE organization_id=? AND user_id=? AND ended_at IS NULL)
                OR EXISTS (SELECT 1 FROM fleet_records WHERE organization_id=? AND user_id=?)
            """, Boolean.class,org,userId,org,userId,org,userId,org,userId))) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Resolve vehicle and trip assignments, open shifts and employee records before changing the user type");
        }
        int changed = db.update("""
            UPDATE users SET email=?,password_hash=COALESCE(?,password_hash),role=?,
                name=CASE WHEN ?::text IS NULL THEN name ELSE NULLIF(?,'') END,
                enabled=COALESCE(?,enabled),
                session_version=session_version + CASE WHEN ?::text IS NOT NULL OR email<>? OR role<>?
                    OR (enabled AND ?::boolean IS FALSE) THEN 1 ELSE 0 END
            WHERE organization_id=? AND id=? AND account_revision=?
              AND (email<>? OR (?='ADMIN' AND email=? AND coalesce(?,true)))
            """, email,hash,user.role(),name,name,user.enabled(),hash,email,user.role(),user.enabled(),org,userId,user.accountRevision(),jwt.getSubject(),user.role(),email,user.enabled());
        if (changed == 0) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
    }

    @PostMapping("/users/{id}/revoke-sessions")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Transactional
    void revokeSessions(@AuthenticationPrincipal Jwt jwt,@PathVariable long id) {
        Tracking.requireAdmin(jwt);
        String org = jwt.getClaimAsString("org");
        if (db.update("UPDATE users SET session_version=session_version+1 WHERE organization_id=? AND id=?",org,id)==0) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        }
        tracking.audit(jwt,"revoke:user-sessions:"+id);
    }

    @PostMapping("/devices/{id}/revoke-tracker")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Transactional
    void revokeTracker(@AuthenticationPrincipal Jwt jwt,@PathVariable String id) {
        Tracking.requireAdmin(jwt);
        String org = jwt.getClaimAsString("org");
        long actor = ((Number)jwt.getClaims().get("uid")).longValue();
        PhoneVehicleLinks.lock(db,org);
        if (!Boolean.TRUE.equals(db.queryForObject("""
            SELECT EXISTS (SELECT 1 FROM devices WHERE organization_id=? AND id=? AND vehicle_id=id
                            AND fleet_device_label(id)<>id)
            """,Boolean.class,org,id))) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        int changed = db.update("""
            INSERT INTO phone_trackers(device_id,organization_id,revoked_at,revoked_by)
            VALUES (?,?,clock_timestamp(),?) ON CONFLICT(device_id) DO UPDATE
            SET revoked_at=clock_timestamp(),revoked_by=excluded.revoked_by
            WHERE phone_trackers.organization_id=excluded.organization_id AND phone_trackers.revoked_at IS NULL
            """,id,org,actor);
        if (changed==0) return;
        db.update("""
            UPDATE phone_vehicle_links SET unlinked_at=clock_timestamp()
            WHERE organization_id=? AND device_id=? AND unlinked_at IS NULL
            """,org,id);
        db.update("DELETE FROM device_heartbeat WHERE device_id=?",id);
        tracking.audit(jwt,"revoke:phone-tracker:"+id);
    }

    @DeleteMapping("/{type}/{id}")
    @Transactional
    void delete(@AuthenticationPrincipal Jwt jwt, @PathVariable String type, @PathVariable String id,
                @RequestParam(required=false) Integer accountRevision) {
        Tracking.requireAdmin(jwt);
        Resource resource = Resource.parse(type);
        String org = jwt.getClaimAsString("org");
        PhoneVehicleLinks.lock(db,org);
        if ("demo".equals(org) && (resource == Resource.DEVICES || resource == Resource.VEHICLES)
            && Boolean.TRUE.equals(db.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM simulator_slots WHERE device_id=? AND state<>'RETIRED')
                """,Boolean.class,id))) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,"Delete simulator-generated assets from Simulation");
        }
        if (resource == Resource.DEVICES && Boolean.TRUE.equals(db.queryForObject("""
            SELECT EXISTS (SELECT 1 FROM devices WHERE organization_id=? AND id=?
                            AND vehicle_id=id AND fleet_device_label(id)<>id)
            """,Boolean.class,org,id))) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,"Revoke the tracker to preserve its history");
        }
        try {
            int changed;
            if (resource == Resource.USERS) {
                if (accountRevision == null || accountRevision < 0)
                    throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "An account revision is required. Refresh the user list.");
                long accountId=numericId(id);
                // The caller must delete the exact account version reviewed.
                // Keep the row lock through deletion and audit, even if a
                // concurrent editor bypasses the organization-level lock.
                var existing=db.queryForList("""
                    SELECT email,account_revision FROM users WHERE organization_id=? AND id=? FOR UPDATE
                    """,org,accountId);
                if (existing.isEmpty()) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
                var account=existing.getFirst();
                // Preserve the self-delete prohibition regardless of a concurrent email change.
                if (account.get("email").equals(jwt.getSubject())
                    || (jwt.getClaim("uid") instanceof Number actor && actor.longValue()==accountId))
                    throw new ResponseStatusException(HttpStatus.NOT_FOUND);
                if (!accountRevision.equals(account.get("account_revision")))
                    throw new ResponseStatusException(HttpStatus.CONFLICT,
                        "This account changed since you reviewed it. Refresh and review before deleting.");
                changed=db.update("DELETE FROM users WHERE organization_id=? AND id=? AND account_revision=?",
                    org,accountId,accountRevision);
            } else changed=db.update("DELETE FROM " + resource.table() + " WHERE organization_id=? AND id=?", org,id);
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

    private static String registration(String value) {
        String cleaned = FleetRecords.optional(value,32);
        return cleaned == null ? null : FleetRecords.optional(cleaned.toUpperCase(java.util.Locale.ROOT),32);
    }

    private static String optional(String value) { return value == null || value.isBlank() ? null : value; }
}
