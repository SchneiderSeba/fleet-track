package ie.fleettrack;

import java.awt.Color;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.UUID;
import javax.imageio.ImageIO;
import javax.imageio.stream.MemoryCacheImageInputStream;
import org.springframework.http.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.*;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/admin/{type}/{id}/photo")
class AdministrationPhotos {
    private static final long MAX_BYTES = 2L * 1024 * 1024;
    private final JdbcTemplate db;

    private final Tracking tracking;

    AdministrationPhotos(JdbcTemplate db, Tracking tracking) { this.db = db; this.tracking = tracking; }

    @GetMapping
    ResponseEntity<byte[]> get(@AuthenticationPrincipal Jwt jwt, @PathVariable String type, @PathVariable String id) {
        Tracking.requireAdmin(jwt);
        return db.query("SELECT card_photo FROM " + table(type) +
            " WHERE organization_id=? AND id=? AND card_photo IS NOT NULL", result -> {
                if (!result.next()) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
                return ResponseEntity.ok().cacheControl(CacheControl.noStore()).contentType(MediaType.IMAGE_JPEG)
                    .header("X-Content-Type-Options","nosniff").body(result.getBytes(1));
            }, jwt.getClaimAsString("org"), id(type,id));
    }

    @Transactional
    @PutMapping(consumes=MediaType.MULTIPART_FORM_DATA_VALUE)
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void save(@AuthenticationPrincipal Jwt jwt, @PathVariable String type, @PathVariable String id,
              @RequestParam("photo") MultipartFile file) {
        Tracking.requireAdmin(jwt);
        String table = table(type);
        Object key = id(type,id);
        String org = jwt.getClaimAsString("org");
        if (file.getSize() > MAX_BYTES) throw new ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE);
        byte[] image = encode(file);
        PhoneVehicleLinks.lock(db,org);
        int changed = db.update("UPDATE " + table +
            " SET card_photo=?,card_photo_revision=? WHERE organization_id=? AND id=?",
            image, UUID.randomUUID(),org,key);
        if (changed == 0) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        // Treat adding a photo as an administrative edit for simulator cleanup protection.
        tracking.audit(jwt,"save:" + table + ":" + id);
    }

    @DeleteMapping
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void remove(@AuthenticationPrincipal Jwt jwt, @PathVariable String type, @PathVariable String id) {
        Tracking.requireAdmin(jwt);
        int changed = db.update("UPDATE " + table(type) +
            " SET card_photo=NULL,card_photo_revision=NULL WHERE organization_id=? AND id=?",
            jwt.getClaimAsString("org"),id(type,id));
        if (changed == 0) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
    }

    private static String table(String type) {
        return switch (type) {
            case "fleets", "vehicles", "users", "devices" -> type;
            default -> throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        };
    }

    private static Object id(String type,String id) {
        if (!type.equals("users")) return id;
        try { return Long.valueOf(id); }
        catch (NumberFormatException error) { throw new ResponseStatusException(HttpStatus.NOT_FOUND); }
    }

    private static byte[] encode(MultipartFile file) {
        // Decode and normalize instead of serving user-supplied bytes or trusting their MIME header.
        try (var stream = new MemoryCacheImageInputStream(file.getInputStream())) {
            var readers = ImageIO.getImageReaders(stream);
            if (!readers.hasNext()) throw invalidImage();
            var reader = readers.next();
            try {
                String format = reader.getFormatName();
                if (!format.equalsIgnoreCase("jpeg") && !format.equalsIgnoreCase("png")) throw invalidImage();
                reader.setInput(stream,true,true);
                int width = reader.getWidth(0), height = reader.getHeight(0);
                if (width < 1 || height < 1 || width > 4096 || height > 4096
                    || (long) width * height > 12_000_000L) throw invalidImage();
                double scale = Math.min(1,768.0 / Math.max(width,height));
                var normalized = new BufferedImage(Math.max(1,(int)(width*scale)),
                    Math.max(1,(int)(height*scale)),BufferedImage.TYPE_INT_RGB);
                var graphics = normalized.createGraphics();
                try {
                    graphics.setColor(Color.WHITE);
                    graphics.fillRect(0,0,normalized.getWidth(),normalized.getHeight());
                    graphics.setRenderingHint(RenderingHints.KEY_INTERPOLATION,RenderingHints.VALUE_INTERPOLATION_BILINEAR);
                    graphics.drawImage(reader.read(0),0,0,normalized.getWidth(),normalized.getHeight(),null);
                } finally { graphics.dispose(); }
                var bytes = new ByteArrayOutputStream();
                ImageIO.write(normalized,"jpeg",bytes);
                return bytes.toByteArray();
            } finally { reader.dispose(); }
        } catch (IOException | IllegalArgumentException error) {
            throw invalidImage();
        }
    }

    private static ResponseStatusException invalidImage() {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST,
            "Choose a readable JPEG or PNG, up to 4096 pixels per side and 12 megapixels.");
    }
}
