package ie.fleettrack;

import java.util.Objects;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.server.ResponseStatusException;

final class PhoneVehicleLinks {
    private PhoneVehicleLinks() {}

    // Share the lock already used for trip dispatch. All administrative and
    // automatic association changes take it before reading/changing a link.
    static void lock(JdbcTemplate db, String org) {
        if (db.queryForList("SELECT id FROM organizations WHERE id=? FOR NO KEY UPDATE",String.class,org).isEmpty()) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        }
    }

    static void closeChangedAssignments(JdbcTemplate db, String org) {
        db.update("""
            UPDATE phone_vehicle_links l SET unlinked_at=clock_timestamp()
            WHERE l.organization_id=? AND l.unlinked_at IS NULL AND NOT EXISTS (
              SELECT 1 FROM vehicles v JOIN users u ON u.id=v.driver_user_id AND u.organization_id=v.organization_id
              WHERE v.organization_id=l.organization_id AND v.id=l.vehicle_id AND u.id=l.driver_user_id
                AND u.enabled AND u.role='DRIVER'
            )
            """,org);
    }

    static void attach(JdbcTemplate db, String org, long driver, String device) {
        // Never move a physical or manually linked device. Multiple assigned
        // vehicles are deliberately not resolved by guessing.
        var candidates = db.queryForList("""
            SELECT v.id FROM vehicles v JOIN users u ON u.id=v.driver_user_id AND u.organization_id=v.organization_id
            WHERE v.organization_id=? AND u.id=? AND u.enabled AND u.role='DRIVER'
              AND fleet_device_label(v.id)=v.id
            ORDER BY v.id LIMIT 2
            """,String.class,org,driver);
        if (candidates.size()!=1) return;
        String vehicle = candidates.getFirst();
        db.update("""
            INSERT INTO phone_vehicle_links(device_id,organization_id,vehicle_id,driver_user_id)
            SELECT d.id,d.organization_id,?,?
            FROM devices d WHERE d.id=? AND d.organization_id=? AND d.vehicle_id=d.id
              AND fleet_device_label(d.id)<>d.id
              AND NOT EXISTS (SELECT 1 FROM devices existing WHERE existing.organization_id=d.organization_id
                              AND existing.vehicle_id=?)
              AND NOT EXISTS (SELECT 1 FROM phone_vehicle_links existing WHERE existing.organization_id=d.organization_id
                              AND existing.unlinked_at IS NULL AND (existing.device_id=d.id OR existing.vehicle_id=?))
            """,vehicle,driver,device,org,vehicle,vehicle);
    }

    record Device(String deviceId, String label, String vehicleName, String vehicleLink) {}

    static Device status(JdbcTemplate db, String org, long driver, String device) {
        var items = db.query("""
            SELECT fleet_device_label(d.id) AS label,v.name,v.id,l.device_id IS NOT NULL AS auto
            FROM devices d LEFT JOIN phone_vehicle_links l ON l.device_id=d.id
              AND l.organization_id=d.organization_id AND l.unlinked_at IS NULL
            JOIN vehicles v ON v.organization_id=d.organization_id AND v.id=coalesce(l.vehicle_id,d.vehicle_id)
            WHERE d.id=? AND d.organization_id=?
            """,(row,i) -> new Device(device,row.getString("label"),
                Objects.equals(row.getString("id"),device) ? null : row.getString("name"),
                row.getBoolean("auto") ? "LINKED" : Objects.equals(row.getString("id"),device) ? "STANDALONE" : "ASSIGNED"),
            device,org);
        if (!items.isEmpty() && items.getFirst().vehicleName()!=null) return items.getFirst();
        var assigned = db.queryForList("""
            SELECT name FROM vehicles WHERE organization_id=? AND driver_user_id=? AND fleet_device_label(id)=id ORDER BY id LIMIT 2
            """,String.class,org,driver);
        String label = db.queryForObject("SELECT fleet_device_label(?)",String.class,device);
        return new Device(device,label,assigned.size()==1 ? assigned.getFirst() : null,
            assigned.size()==1 ? "UNLINKED" : assigned.isEmpty() ? "STANDALONE" : "AMBIGUOUS");
    }
}
