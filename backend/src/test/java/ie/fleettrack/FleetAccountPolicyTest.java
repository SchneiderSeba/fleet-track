package ie.fleettrack;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;

class FleetAccountPolicyTest {
    private static final String JWT = "test-jwt-key-over-thirty-two-bytes";
    private static final String DEVICE = "device-key-for-isolated-test";
    private static final String TRACCAR = "traccar-password-for-isolated-test";

    @Test void hostedProductionCannotEnableDemo() {
        assertThrows(IllegalArgumentException.class,
            () -> new FleetAccountPolicy("demo", "Production", JWT, DEVICE, TRACCAR, ""));
        assertThrows(IllegalArgumentException.class,
            () -> new FleetAccountPolicy("unexpected", "", JWT, DEVICE, TRACCAR, ""));
    }

    @Test void productionRejectsExampleConfigurationWithoutEchoingTheValues() {
        var rejected = assertThrows(IllegalArgumentException.class,
            () -> new FleetAccountPolicy("production", "", JWT, "fleettrack-local-device", TRACCAR, ""));
        assertTrue(rejected.getMessage().contains("FLEET_DEVICE_SECRET"));
        assertFalse(rejected.getMessage().contains("fleettrack-local-device"));
        assertThrows(IllegalArgumentException.class,
            () -> new FleetAccountPolicy("production", "", JWT, DEVICE, TRACCAR, "fleettrack-local-db"));
        assertThrows(IllegalArgumentException.class,
            () -> new FleetAccountPolicy("production", "", "", DEVICE, TRACCAR, ""));
    }

    @Test void productionBlocksDemoCredentialsWithoutBlockingNamedAccounts() {
        var policy = new FleetAccountPolicy("production", "", JWT, DEVICE, TRACCAR, "");
        assertFalse(policy.accountAllowed("Admin@fleettrack.local"));
        assertFalse(policy.accountAllowed("operator@fleettrack.local"));
        assertFalse(policy.accountAllowed("driver@fleettrack.local"));
        assertFalse(policy.passwordAllowed("fleettrack-demo"));
        assertTrue(policy.accountAllowed("supervisor@example.test"));
        assertTrue(policy.validBootstrapPassword("long-integration-test-password"));
        assertFalse(policy.validBootstrapPassword("short"));
        assertFalse(policy.validBootstrapPassword("🚚".repeat(19)));
    }

    @Test void explicitSandboxModeKeepsLocalDemoWorking() {
        var policy = new FleetAccountPolicy("demo", "", JWT, "fleettrack-local-device", TRACCAR, "fleettrack-local-db");
        assertTrue(policy.accountAllowed("admin@fleettrack.local"));
        assertTrue(policy.passwordAllowed("fleettrack-demo"));
    }
}
