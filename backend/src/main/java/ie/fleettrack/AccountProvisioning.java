package ie.fleettrack;

import java.util.Locale;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

@Component
class AccountProvisioning implements ApplicationRunner {
    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final BCryptPasswordEncoder passwords;
    private final FleetAccountPolicy policy;
    private final String demoPassword, demoDriverPassword, bootstrapEmail, bootstrapPassword;

    AccountProvisioning(JdbcTemplate db, TransactionTemplate tx, BCryptPasswordEncoder passwords,
                        FleetAccountPolicy policy,
                        @Value("${FLEET_PASSWORD:}") String demoPassword,
                        @Value("${FLEET_DRIVER_PASSWORD:}") String demoDriverPassword,
                        @Value("${FLEET_BOOTSTRAP_ADMIN_EMAIL:}") String bootstrapEmail,
                        @Value("${FLEET_BOOTSTRAP_ADMIN_PASSWORD:}") String bootstrapPassword) {
        this.db = db;
        this.tx = tx;
        this.passwords = passwords;
        this.policy = policy;
        this.demoPassword = demoPassword;
        this.demoDriverPassword = demoDriverPassword;
        this.bootstrapEmail = bootstrapEmail.strip().toLowerCase(Locale.ROOT);
        this.bootstrapPassword = bootstrapPassword;
    }

    @Override public void run(ApplicationArguments args) {
        boolean bootstrap = !bootstrapEmail.isEmpty() || !bootstrapPassword.isEmpty();
        if (bootstrap && (policy.demo() || !policy.accountAllowed(bootstrapEmail) ||
            bootstrapEmail.length() > 254 || !bootstrapEmail.matches("[^@\\s]+@[^@\\s]+") ||
            !policy.validBootstrapPassword(bootstrapPassword))) {
            throw new IllegalArgumentException("Configure a named bootstrap admin and a non-example 16–72 byte password, only in production mode");
        }
        if (policy.demo() && demoPassword.isBlank()) {
            throw new IllegalArgumentException("FLEET_PASSWORD is required for demo mode");
        }
        tx.executeWithoutResult(status -> {
            // These are also referenced by the simulator; neither row grants access.
            db.update("INSERT INTO organizations VALUES ('demo', 'Dublin Operations') ON CONFLICT DO NOTHING");
            db.update("INSERT INTO fleets VALUES ('demo', 'dublin', 'Dublin fleet') ON CONFLICT DO NOTHING");
            if (policy.demo()) {
                seedDemo(FleetAccountPolicy.DEMO_ADMIN, demoPassword, "ADMIN");
                if (!demoDriverPassword.isBlank()) seedDemo(FleetAccountPolicy.DEMO_DRIVER, demoDriverPassword, "DRIVER");
            } else if (bootstrap) {
                // INSERT is the concurrency fence. Failed account creation rolls back
                // the marker; a later restart cannot recreate or reset that account.
                int claimed = db.update("""
                    INSERT INTO fleet_admin_bootstrap (organization_id) VALUES ('demo')
                    ON CONFLICT DO NOTHING
                    """);
                if (claimed == 1) {
                    int created = db.update("""
                        INSERT INTO users (organization_id,email,password_hash,role)
                        SELECT 'demo',?,?,'ADMIN' WHERE NOT EXISTS (SELECT 1 FROM users WHERE lower(email)=?)
                        ON CONFLICT DO NOTHING
                        """, bootstrapEmail, passwords.encode(bootstrapPassword), bootstrapEmail);
                    if (created != 1) throw new IllegalStateException("Bootstrap admin already exists; remove bootstrap settings and use the existing account");
                }
            }
        });
    }

    private void seedDemo(String email, String password, String role) {
        db.update("""
            INSERT INTO users (organization_id,email,password_hash,role)
            VALUES ('demo',?,?,?) ON CONFLICT DO NOTHING
            """, email, passwords.encode(password), role);
    }
}
