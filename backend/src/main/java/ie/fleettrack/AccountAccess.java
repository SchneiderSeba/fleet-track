package ie.fleettrack;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.stereotype.Component;

@Component
class AccountAccess {
    private final JdbcTemplate db;

    AccountAccess(JdbcTemplate db) { this.db = db; }

    boolean current(Jwt jwt) {
        Object accountId = jwt.getClaims().get("uid");
        if (!(accountId instanceof Number id)) return false;
        return Boolean.TRUE.equals(db.queryForObject("""
            SELECT EXISTS (SELECT 1 FROM users
              WHERE id=? AND organization_id=? AND email=? AND role=? AND enabled)
            """, Boolean.class,id.longValue(),jwt.getClaimAsString("org"),jwt.getSubject(),jwt.getClaimAsString("role")));
    }
}
