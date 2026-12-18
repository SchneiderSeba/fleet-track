package ie.fleettrack;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.stereotype.Component;

@Component
class AccountAccess {
    private final JdbcTemplate db;

    private final FleetAccountPolicy policy;

    AccountAccess(JdbcTemplate db, FleetAccountPolicy policy) { this.db = db; this.policy = policy; }

    boolean current(Jwt jwt) {
        Object accountId = jwt.getClaims().get("uid");
        if (!(accountId instanceof Number id) || !policy.accountAllowed(jwt.getSubject())) return false;
        Object sessionVersion = jwt.getClaims().get("sv");
        // Pre-V21 signed tokens represent the initial generation. They work
        // only until this account first changes generation or they expire.
        if (sessionVersion != null && !(sessionVersion instanceof Number)) return false;
        long version = sessionVersion == null ? 1 : ((Number)sessionVersion).longValue();
        return Boolean.TRUE.equals(db.queryForObject("""
            SELECT EXISTS (SELECT 1 FROM users
              WHERE id=? AND organization_id=? AND email=? AND role=? AND enabled AND session_version=?)
            """, Boolean.class,id.longValue(),jwt.getClaimAsString("org"),jwt.getSubject(),jwt.getClaimAsString("role"),version));
    }
}
