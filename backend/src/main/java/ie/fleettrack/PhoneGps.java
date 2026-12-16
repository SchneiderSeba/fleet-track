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
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/phone")
class PhoneGps {
    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final RestClient traccar;
    private final RestClient osmand;

    PhoneGps(JdbcTemplate db, TransactionTemplate tx,
        @Value("${TRACCAR_URL:http://traccar:8082}") String traccarUrl,
        @Value("${OSMAND_URL:http://traccar:5055}") String osmandUrl,
        @Value("${TRACCAR_PASSWORD}") String password) {
        this.db = db;
        this.tx = tx;
        var client = java.net.http.HttpClient.newBuilder().connectTimeout(java.time.Duration.ofSeconds(4)).build();
        var factory = new org.springframework.http.client.JdkClientHttpRequestFactory(client);
        factory.setReadTimeout(java.time.Duration.ofSeconds(8));
        traccar = RestClient.builder().baseUrl(traccarUrl).requestFactory(factory)
            .defaultHeaders(headers -> headers.setBasicAuth("simulator@fleettrack.local", password)).build();
        osmand = RestClient.builder().baseUrl(osmandUrl).requestFactory(factory).build();
    }

    static String device(Jwt jwt, UUID browser) {
        String identity = jwt.getClaimAsString("org") + "|" + jwt.getSubject() + "|" + browser;
        return "phone-" + UUID.nameUUIDFromBytes(identity.getBytes(StandardCharsets.UTF_8));
    }

    @GetMapping("/devices/{browser}")
    PhoneVehicleLinks.Device deviceStatus(@AuthenticationPrincipal Jwt jwt,@PathVariable UUID browser) {
        return PhoneVehicleLinks.status(db,jwt.getClaimAsString("org"),driver(jwt),device(jwt,browser));
    }

    @PostMapping("/devices/{browser}")
    synchronized PhoneVehicleLinks.Device register(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID browser,
        @RequestParam(defaultValue="false") boolean attach) {
        String id = device(jwt, browser);
        String org = jwt.getClaimAsString("org");
        String label = db.queryForObject("SELECT fleet_device_label(?)",String.class,id);
        boolean missing = db.queryForObject("SELECT count(*) FROM devices WHERE id=? AND organization_id=?", Long.class, id, org) == 0;
        if (missing) {
            try {
                var match = traccar.get().uri(uri -> uri.path("/api/devices").queryParam("uniqueId", id).build())
                    .retrieve().body(JsonNode.class);
                if (match == null || match.isEmpty()) {
                    traccar.post().uri("/api/devices").body(Map.of("name", label, "uniqueId", id))
                        .retrieve().toBodilessEntity();
                }
            } catch (RestClientException error) {
                throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "GPS device registration unavailable", error);
            }
        }
        if (missing || attach) tx.executeWithoutResult(status -> {
            PhoneVehicleLinks.lock(db,org);
            if (missing) {
                db.update("INSERT INTO vehicles(organization_id,id,name) VALUES (?,?,?) ON CONFLICT DO NOTHING", org,id,label);
                db.update("INSERT INTO devices(id,organization_id,vehicle_id) VALUES (?,?,?) ON CONFLICT DO NOTHING", id,org,id);
            }
            if (attach) PhoneVehicleLinks.attach(db,org,driver(jwt),id);
        });
        return PhoneVehicleLinks.status(db,org,driver(jwt),id);
    }

    private static long driver(Jwt jwt) {
        return ((Number)jwt.getClaims().get("uid")).longValue();
    }

    record Sample(UUID eventId, long sequence, OffsetDateTime recordedAt, double latitude,
        double longitude, double accuracy, Double speed, Double heading, Double altitude) {}

    @PostMapping("/devices/{browser}/positions")
    Map<String,Boolean> position(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID browser,
        @RequestBody Sample sample) {
        String id = device(jwt, browser);
        requireOwnDevice(jwt,id);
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

    @PostMapping("/devices/{browser}/signal-events")
    Map<String,Boolean> signal(@AuthenticationPrincipal Jwt jwt,@PathVariable UUID browser,@RequestBody Signal signal) {
        String id = device(jwt,browser);
        requireOwnDevice(jwt,id);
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

    @PostMapping("/devices/{browser}/heartbeat")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void heartbeat(@AuthenticationPrincipal Jwt jwt,@PathVariable UUID browser,@RequestBody Heartbeat heartbeat) {
        String id = device(jwt,browser);
        requireOwnDevice(jwt,id);
        if (heartbeat.synced() == null) throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        db.update("""
            INSERT INTO device_heartbeat(device_id,synced,received_at) VALUES (?,?,now()) ON CONFLICT(device_id)
            DO UPDATE SET synced=excluded.synced,received_at=excluded.received_at
            """,id,heartbeat.synced());
    }

    private void requireOwnDevice(Jwt jwt,String id) {
        if (!Boolean.TRUE.equals(db.queryForObject(
            "SELECT EXISTS(SELECT 1 FROM devices WHERE id=? AND organization_id=?)",Boolean.class,
            id,jwt.getClaimAsString("org")))) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
    }
}
