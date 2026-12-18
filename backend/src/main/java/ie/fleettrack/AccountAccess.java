package ie.fleettrack;

import java.util.Collection;
import java.util.HashSet;
import java.util.Set;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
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
    private record Account(long id,String org,String email,String role,long version) {}

    private Account claims(Jwt jwt) {
        if (!(jwt.getClaims().get("uid") instanceof Number id) || !policy.accountAllowed(jwt.getSubject())) return null;
        Object sv = jwt.getClaims().get("sv");
        if (sv != null && !(sv instanceof Number)) return null;
        return new Account(id.longValue(),jwt.getClaimAsString("org"),jwt.getSubject(),
            jwt.getClaimAsString("role"),sv == null ? 1 : ((Number)sv).longValue());
    }

    Set<Jwt> current(Collection<Jwt> tokens) {
        var ids = tokens.stream().map(this::claims).filter(java.util.Objects::nonNull).map(Account::id).distinct().toList();
        if (ids.isEmpty()) return Set.of();
        var rows = new NamedParameterJdbcTemplate(db).query("""
            SELECT id,organization_id,email,role,session_version FROM users WHERE enabled AND id IN (:ids)
            """,java.util.Map.of("ids",ids),(rs,n)->new Account(rs.getLong(1),rs.getString(2),
                rs.getString(3),rs.getString(4),rs.getLong(5)));
        var accounts = new HashSet<>(rows);
        var allowed = new HashSet<Jwt>();
        for (Jwt jwt : tokens) if (accounts.contains(claims(jwt))) allowed.add(jwt);
        return allowed;
    }
}
