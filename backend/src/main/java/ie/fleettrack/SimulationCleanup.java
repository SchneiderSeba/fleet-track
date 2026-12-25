package ie.fleettrack;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/simulation/vehicles")
class SimulationCleanup {
    private static final String DEMO = "demo";
    private final JdbcTemplate db;
    private final Tracking tracking;

    SimulationCleanup(JdbcTemplate db, Tracking tracking) {
        this.db=db;
        this.tracking=tracking;
    }

    private static void requireDemoAdmin(Jwt jwt) {
        Tracking.requireAdmin(jwt);
        if (!DEMO.equals(jwt.getClaimAsString("org"))) throw new ResponseStatusException(HttpStatus.FORBIDDEN);
    }

    static boolean hasPending(JdbcTemplate db) {
        return Boolean.TRUE.equals(db.queryForObject("""
            SELECT EXISTS (SELECT 1 FROM simulator_slots WHERE state='PENDING')
            """,Boolean.class));
    }

    // Serialize a simulator write with a cleanup of the same slot. Unregistered
    // IDs may be real legacy hardware and remain outside the simulator lifecycle.
    static boolean accepts(JdbcTemplate db, String id, String token) {
        if (id == null || !id.matches("sim-[0-9]{3}")) return true;
        var rows=db.queryForList("""
            SELECT generation::text AS generation,state,accept_legacy
            FROM simulator_slots WHERE device_id=? FOR SHARE
            """,id);
        if (rows.isEmpty()) return true;
        var slot=rows.getFirst();
        return "ACTIVE".equals(slot.get("state")) && (slot.get("generation").equals(token)
            || ((token == null || token.isEmpty()) && Boolean.TRUE.equals(slot.get("accept_legacy"))));
    }

    private List<Map<String,Object>> inventory() {
        return db.queryForList("""
            SELECT s.device_id AS id,v.name,s.state,
              CASE WHEN s.state='PENDING' THEN NULL
                WHEN d.id IS NULL OR v.id IS NULL OR v.id<>d.vehicle_id THEN 'Device or vehicle association changed'
                WHEN v.fleet_id IS DISTINCT FROM 'dublin' OR
                  num_nonnulls(v.driver_user_id,v.legacy_driver_id,v.registration,v.make,v.model)>0 THEN 'Vehicle has fleet records or a driver'
                WHEN EXISTS (SELECT 1 FROM trips t WHERE t.organization_id='demo'
                  AND (t.vehicle_id=v.id OR t.gps_device_id=d.id)) THEN 'Vehicle or GPS is used by a trip'
                WHEN EXISTS (SELECT 1 FROM fleet_records r WHERE r.organization_id='demo' AND r.vehicle_id=v.id)
                  OR EXISTS (SELECT 1 FROM phone_vehicle_links l WHERE l.organization_id='demo'
                    AND (l.vehicle_id=v.id OR l.device_id=d.id)) THEN 'Vehicle is used by fleet or phone records'
                WHEN EXISTS (SELECT 1 FROM vehicle_technical_profiles x WHERE x.organization_id='demo' AND x.vehicle_id=v.id)
                  OR EXISTS (SELECT 1 FROM vehicle_odometer_readings x WHERE x.organization_id='demo' AND x.vehicle_id=v.id)
                  OR EXISTS (SELECT 1 FROM vehicle_installed_parts x WHERE x.organization_id='demo' AND x.vehicle_id=v.id)
                  OR EXISTS (SELECT 1 FROM vehicle_maintenance_plans x WHERE x.organization_id='demo' AND x.vehicle_id=v.id)
                  THEN 'Vehicle has technical or maintenance records'
                WHEN EXISTS (SELECT 1 FROM audit_logs a WHERE a.organization_id='demo'
                  AND a.action IN ('save:vehicles:'||v.id,'save:devices:'||d.id)
                  AND a.id > coalesce((SELECT max(previous.id) FROM audit_logs previous
                    WHERE previous.organization_id='demo' AND previous.action='simulation:delete:'||s.device_id),0))
                  THEN 'Vehicle or GPS was changed in Administration'
              END AS blocked_reason
            FROM simulator_slots s LEFT JOIN devices d ON d.id=s.device_id AND d.organization_id='demo'
            LEFT JOIN vehicles v ON v.organization_id='demo' AND v.id=s.device_id
            WHERE s.state IN ('ACTIVE','PENDING') ORDER BY s.device_id
            """);
    }

    @GetMapping
    List<Map<String,Object>> list(@AuthenticationPrincipal Jwt jwt) {
        requireDemoAdmin(jwt);
        return inventory();
    }

    record Result(List<String> deleted, List<String> protectedIds) {}

    @DeleteMapping({"", "/{id}"})
    @Transactional
    Result delete(@AuthenticationPrincipal Jwt jwt, @PathVariable(required=false) String id,
                  @RequestParam(defaultValue="false") boolean confirm) {
        requireDemoAdmin(jwt);
        if (!confirm) throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"Confirm deletion first");
        if (id != null && !id.matches("sim-[0-9]{3}")) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        PhoneVehicleLinks.lock(db,DEMO);
        var entries=inventory();
        var deleted=new ArrayList<String>();
        var protectedIds=new ArrayList<String>();
        boolean found=false;
        for (var entry : entries) {
            String device=(String) entry.get("id");
            if (id != null && !id.equals(device)) continue;
            found=true;
            if (!"ACTIVE".equals(entry.get("state"))) continue;
            if (entry.get("blocked_reason") != null) {
                if (id != null) throw new ResponseStatusException(HttpStatus.CONFLICT,(String) entry.get("blocked_reason"));
                protectedIds.add(device);
                continue;
            }
            // Take the slot lock before deleting children. Any in-flight simulator
            // writes finish before this, and late writes see the generation fence.
            db.update("""
                UPDATE simulator_slots SET state='PENDING',retiring_generation=generation,retiring_legacy=accept_legacy,
                    generation=?,accept_legacy=false
                WHERE device_id=? AND state='ACTIVE'
                """,UUID.randomUUID(),device);
            try {
                for (String table : List.of("telemetry_inbox","gps_positions","signal_events","device_heartbeat","reconstruction_attempts")) {
                    db.update("DELETE FROM " + table + " WHERE device_id=?",device);
                }
                db.update("DELETE FROM devices WHERE id=? AND organization_id='demo' AND vehicle_id=?",device,device);
                db.update("DELETE FROM vehicles WHERE organization_id='demo' AND id=?",device);
            } catch (DataIntegrityViolationException conflict) {
                throw new ResponseStatusException(HttpStatus.CONFLICT,"Vehicle is in use. No simulation data was deleted.",conflict);
            }
            tracking.audit(jwt,"simulation:delete:"+device);
            deleted.add(device);
        }
        if (id != null && !found) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        if (!deleted.isEmpty()) {
            db.update("""
                INSERT INTO simulation_settings (organization_id,options)
                VALUES ('demo','{"state":"stopped","vehicles":3}')
                ON CONFLICT (organization_id) DO UPDATE SET
                  options=jsonb_set(simulation_settings.options,'{state}','"stopped"'),updated_at=now()
                """);
        }
        return new Result(deleted,protectedIds);
    }
}
