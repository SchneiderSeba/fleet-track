package ie.fleettrack;

import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Set;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
class FleetAccountPolicy {
    static final String DEMO_ADMIN = "admin@fleettrack.local";
    static final String DEMO_DRIVER = "driver@fleettrack.local";
    private static final Set<String> DEMO_EMAILS = Set.of(DEMO_ADMIN, DEMO_DRIVER, "operator@fleettrack.local");
    private static final Set<String> EXAMPLES = Set.of(
        "fleettrack-demo", "fleettrack-driver", "fleettrack-local-db",
        "fleettrack-local-only-replace-with-random-secret", "fleettrack-local-device", "fleettrack-local-traccar");

    private final boolean demo;

    FleetAccountPolicy(@Value("${FLEET_DEPLOYMENT_MODE:production}") String mode,
                       @Value("${RAILWAY_ENVIRONMENT_NAME:}") String railwayEnvironment,
                       @Value("${FLEET_JWT_SECRET}") String jwt,
                       @Value("${FLEET_DEVICE_SECRET}") String device,
                       @Value("${TRACCAR_PASSWORD}") String traccar,
                       @Value("${spring.datasource.password:}") String databasePassword) {
        demo = switch (mode.strip().toLowerCase(Locale.ROOT)) {
            case "demo" -> true;
            case "production" -> false;
            default -> throw new IllegalArgumentException("FLEET_DEPLOYMENT_MODE must be production or demo");
        };
        if (demo && "production".equalsIgnoreCase(railwayEnvironment.strip())) {
            throw new IllegalArgumentException("Demo mode is not allowed in Railway production");
        }
        if (!demo) {
            requireNonExample("FLEET_JWT_SECRET", jwt);
            requireNonExample("FLEET_DEVICE_SECRET", device);
            requireNonExample("TRACCAR_PASSWORD", traccar);
            if (!databasePassword.isBlank()) requireNonExample("SPRING_DATASOURCE_PASSWORD", databasePassword);
        }
    }

    boolean demo() { return demo; }

    boolean accountAllowed(String email) {
        return demo || email != null && !DEMO_EMAILS.contains(email.strip().toLowerCase(Locale.ROOT));
    }

    boolean passwordAllowed(String password) {
        return demo || password != null && !example(password);
    }

    boolean validBootstrapPassword(String password) {
        int bytes = password.getBytes(StandardCharsets.UTF_8).length;
        return !password.isBlank() && bytes >= 16 && bytes <= 72 && !example(password);
    }

    private static boolean example(String value) {
        return EXAMPLES.contains(value.strip().toLowerCase(Locale.ROOT));
    }

    private static void requireNonExample(String name, String value) {
        if (value.isBlank() || example(value)) {
            throw new IllegalArgumentException(name + " must not be blank or an example value in production");
        }
    }
}
