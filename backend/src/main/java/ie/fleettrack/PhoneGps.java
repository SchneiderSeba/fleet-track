package ie.fleettrack;

import com.fasterxml.jackson.databind.JsonNode;
import java.nio.charset.StandardCharsets;
import java.time.OffsetDateTime;
import java.util.UUID;
import java.util.Map;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/phone")
class PhoneGps {
    private final JdbcTemplate db;
    private final RestClient traccar;
    private final RestClient osmand;

    PhoneGps(JdbcTemplate db,
        @Value("${TRACCAR_URL:http://traccar:8082}") String traccarUrl,
        @Value("${OSMAND_URL:http://traccar:5055}") String osmandUrl,
        @Value("${TRACCAR_PASSWORD}") String password) {
        this.db = db;
        var client = java.net.http.HttpClient.newBuilder().connectTimeout(java.time.Duration.ofSeconds(4)).build();
        var factory = new org.springframework.http.client.JdkClientHttpRequestFactory(client);
        factory.setReadTimeout(java.time.Duration.ofSeconds(8));
        traccar = RestClient.builder().baseUrl(traccarUrl).requestFactory(factory)
            .defaultHeaders(headers -> headers.setBasicAuth("simulator@fleettrack.local", password)).build();
        osmand = RestClient.builder().baseUrl(osmandUrl).requestFactory(factory).build();
    }

    private static String deviceId(String identity) {
        return "phone-" + UUID.nameUUIDFromBytes(identity.getBytes(StandardCharsets.UTF_8));
    }

    private static String stableId(String org, long owner, UUID browser) {
        return deviceId("tracker-v2|" + owner + "|" + browser + "|" + org);
    }

    @GetMapping("/trackers/{browser}")
    PhoneVehicleLinks.Device deviceStatus(@AuthenticationPrincipal Jwt jwt,@PathVariable UUID browser) {
        var org = jwt.getClaimAsString("org");
        var tracker = tracker(org,driver(jwt),browser,false);
        return PhoneVehicleLinks.status(db,org,driver(jwt),
            tracker == null ? stableId(org,driver(jwt),browser) : tracker.id());
    }

    // Only the old browser ID is used to locate a device. No legacy queue is
    // authorized by this operation: unversioned readings have no owner stamp.
    record Enrollment(UUID legacyBrowser) {}

    @PostMapping("/trackers/{browser}")
    @Transactional
    PhoneVehicleLinks.Device register(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID browser,
        @RequestParam(defaultValue="false") boolean attach, @RequestBody(required=false) Enrollment enrollment) {
        String org = jwt.getClaimAsString("org");
        long owner = driver(jwt);
        PhoneVehicleLinks.lock(db,org);
        Tracker tracker = tracker(org,owner,browser,true);
        String id;
        if (tracker != null) {
            id = tracker.id();
        } else {
            var legacyBrowser = enrollment == null ? null : enrollment.legacyBrowser();
            String legacyId = legacyBrowser == null ? null : deviceId(org + "|" + jwt.getSubject() + "|" + legacyBrowser);
            if (legacyId != null && verifiedLegacy(org,owner,legacyId)) {
                id = legacyId;
            } else {
                id = stableId(org,owner,browser);
                if (Boolean.TRUE.equals(db.queryForObject("SELECT EXISTS(SELECT 1 FROM devices WHERE id=?)",
                        Boolean.class,id))) {
                    throw new ResponseStatusException(HttpStatus.CONFLICT,"GPS tracker identifier is already in use");
                }
                String label = db.queryForObject("SELECT fleet_device_label(?)",String.class,id);
                ensureTraccar(id,label);
                db.update("INSERT INTO vehicles(organization_id,id,name) VALUES (?,?,?)",org,id,label);
                db.update("INSERT INTO devices(id,organization_id,vehicle_id) VALUES (?,?,?)",id,org,id);
            }
            db.update("""
                INSERT INTO phone_trackers(device_id,organization_id,owner_user_id,browser_id)
                VALUES (?,?,?,?)
                """,id,org,owner,browser);
        }
        if (attach) PhoneVehicleLinks.attach(db,org,owner,id);
        return PhoneVehicleLinks.status(db,org,owner,id);
    }

    private boolean verifiedLegacy(String org,long owner,String id) {
        return Boolean.TRUE.equals(db.queryForObject("""
            SELECT EXISTS (
              SELECT 1 FROM devices d WHERE d.id=? AND d.organization_id=? AND d.vehicle_id=d.id
                AND NOT EXISTS (SELECT 1 FROM phone_trackers t WHERE t.device_id=d.id)
                AND EXISTS (SELECT 1 FROM phone_vehicle_links l WHERE l.device_id=d.id
                            AND l.organization_id=d.organization_id AND l.driver_user_id=?)
                AND NOT EXISTS (SELECT 1 FROM phone_vehicle_links l WHERE l.device_id=d.id
                                AND (l.organization_id<>d.organization_id OR l.driver_user_id<>?))
            )
            """,Boolean.class,id,org,owner,owner));
    }

    private void ensureTraccar(String id,String label) {
        try {
            var match = traccar.get().uri(uri -> uri.path("/api/devices").queryParam("uniqueId",id).build())
                .retrieve().body(JsonNode.class);
            if (match == null || match.isEmpty()) {
                traccar.post().uri("/api/devices").body(Map.of("name",label,"uniqueId",id)).retrieve().toBodilessEntity();
            }
        } catch (RestClientException error) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,"GPS device registration unavailable",error);
        }
    }

    private record Tracker(String id,boolean revoked) {}

    private Tracker tracker(String org,long owner,UUID browser,boolean lock) {
        var entries = db.query("""
            SELECT device_id,revoked_at IS NOT NULL AS revoked FROM phone_trackers
            WHERE organization_id=? AND owner_user_id=? AND browser_id=?
            """ + (lock ? " FOR SHARE" : ""),
            (row,i) -> new Tracker(row.getString("device_id"),row.getBoolean("revoked")),org,owner,browser);
        if (entries.isEmpty()) return null;
        var result = entries.getFirst();
        if (result.revoked()) throw new ResponseStatusException(HttpStatus.GONE,"GPS tracker access was revoked");
        return result;
    }

    String requireOwnDevice(Jwt jwt,UUID browser) {
        var tracker = tracker(jwt.getClaimAsString("org"),driver(jwt),browser,true);
        if (tracker == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        return tracker.id();
    }

    private static long driver(Jwt jwt) {
        return ((Number)jwt.getClaims().get("uid")).longValue();
    }

    record Sample(UUID eventId, long sequence, OffsetDateTime recordedAt, double latitude,
        double longitude, double accuracy, Double speed, Double heading, Double altitude) {}

    @PostMapping("/trackers/{browser}/positions")
    @Transactional
    Map<String,Boolean> position(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID browser,
        @RequestBody Sample sample) {
        String id = requireOwnDevice(jwt,browser);
        if (sample.eventId() == null || sample.recordedAt() == null || sample.sequence() < 0
            || sample.recordedAt().isAfter(OffsetDateTime.now().plusMinutes(2))
            || !(Math.abs(sample.latitude()) <= 90 && Math.abs(sample.longitude()) <= 180)
            || !(sample.accuracy() >= 0 && sample.accuracy() < 100_000)
            || (sample.speed() != null && !(sample.speed() >= 0 && sample.speed() <= 150))
            || (sample.heading() != null && !(sample.heading() >= 0 && sample.heading() <= 360))
            || (sample.altitude() != null && !Double.isFinite(sample.altitude()))) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        }
        String event = sample.eventId().toString();
        boolean committed = db.queryForObject(
            "SELECT count(*) FROM gps_positions WHERE device_id=? AND event_id=?", Long.class, id,event) > 0;
        if (!committed) {
            try {
                var form = new org.springframework.util.LinkedMultiValueMap<String,String>();
                Map.ofEntries(Map.entry("id",id),Map.entry("timestamp",sample.recordedAt().toInstant().toString()),
                    Map.entry("lat",sample.latitude()),Map.entry("lon",sample.longitude()),Map.entry("valid",1),
                    Map.entry("fleetEventId",event),Map.entry("fleetSequence",sample.sequence()),
                    Map.entry("accuracy",sample.accuracy()),Map.entry("speed",sample.speed() == null ? 0 : sample.speed()*1.943844),
                    Map.entry("fleetSpeedMeasured",sample.speed() == null ? 0 : 1),
                    Map.entry("bearing",sample.heading() == null ? 0 : sample.heading())
                ).forEach((key,value) -> form.add(key,value.toString()));
                if (sample.altitude() != null) form.add("altitude",sample.altitude().toString());
                osmand.post().contentType(org.springframework.http.MediaType.APPLICATION_FORM_URLENCODED)
                    .body(form).retrieve().toBodilessEntity();
            } catch (RestClientException error) {
                throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "GPS delivery pending", error);
            }
        }
        db.update("""
            INSERT INTO device_heartbeat VALUES (?,true,now()) ON CONFLICT(device_id)
            DO UPDATE SET received_at=excluded.received_at
            """, id);
        return Map.of("committed",committed);
    }

    record Signal(UUID eventId, OffsetDateTime recordedAt, String status) {}
    record Heartbeat(Boolean synced) {}

    @PostMapping("/trackers/{browser}/signal-events")
    @Transactional
    Map<String,Boolean> signal(@AuthenticationPrincipal Jwt jwt,@PathVariable UUID browser,@RequestBody Signal signal) {
        String id = requireOwnDevice(jwt,browser);
        if (signal.eventId() == null || signal.recordedAt() == null
            || signal.recordedAt().isAfter(OffsetDateTime.now().plusMinutes(2))
            || !("LOST".equals(signal.status()) || "VALID".equals(signal.status()))) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"Invalid GPS signal event");
        }
        db.update("""
            INSERT INTO signal_events(device_id,event_id,recorded_at,gps_status)
            VALUES (?,?,?,?) ON CONFLICT(device_id,event_id) DO NOTHING
            """,id,signal.eventId().toString(),signal.recordedAt(),signal.status());
        return Map.of("committed",true);
    }

    @PostMapping("/trackers/{browser}/heartbeat")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Transactional
    void heartbeat(@AuthenticationPrincipal Jwt jwt,@PathVariable UUID browser,@RequestBody Heartbeat heartbeat) {
        String id = requireOwnDevice(jwt,browser);
        if (heartbeat.synced() == null) throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        db.update("""
            INSERT INTO device_heartbeat(device_id,synced,received_at) VALUES (?,?,now()) ON CONFLICT(device_id)
            DO UPDATE SET synced=excluded.synced,received_at=excluded.received_at
            """,id,heartbeat.synced());
    }

}
