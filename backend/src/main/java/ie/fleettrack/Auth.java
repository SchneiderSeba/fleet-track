package ie.fleettrack;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import javax.crypto.spec.SecretKeySpec;
import com.nimbusds.jose.jwk.source.ImmutableSecret;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.core.OAuth2AuthenticationException;
import org.springframework.security.oauth2.core.OAuth2Error;
import org.springframework.security.oauth2.jwt.*;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@Configuration
class SecurityConfiguration {
    @Bean SecretKeySpec jwtKey(@Value("${FLEET_JWT_SECRET}") String secret) {
        byte[] key = secret.getBytes(StandardCharsets.UTF_8);
        if (key.length < 32) throw new IllegalArgumentException("FLEET_JWT_SECRET needs at least 32 bytes");
        return new SecretKeySpec(key, "HmacSHA256");
    }

    @Bean JwtDecoder decoder(SecretKeySpec key) { return NimbusJwtDecoder.withSecretKey(key).build(); }
    @Bean JwtEncoder encoder(SecretKeySpec key) { return new NimbusJwtEncoder(new ImmutableSecret<>(key)); }
    @Bean BCryptPasswordEncoder passwords() { return new BCryptPasswordEncoder(); }

    @Bean SecurityFilterChain filter(HttpSecurity http, AccountAccess accounts) throws Exception {
        return http.csrf(AbstractHttpConfigurer::disable)
            .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
            .authorizeHttpRequests(rules -> rules
                .requestMatchers("/actuator/health", "/api/login", "/internal/**", "/ws").permitAll()
                .requestMatchers("/api/phone/**").hasRole("DRIVER")
                .requestMatchers("/api/admin/**").hasRole("ADMIN")
                .anyRequest().hasRole("ADMIN"))
            .oauth2ResourceServer(oauth -> oauth.jwt(jwt -> jwt.jwtAuthenticationConverter(token -> {
                if (!accounts.current(token)) throw new OAuth2AuthenticationException(new OAuth2Error("invalid_token"));
                return new JwtAuthenticationToken(token,
                    List.of(new SimpleGrantedAuthority("ROLE_" + token.getClaimAsString("role"))));
            }))).build();
    }
}

@RestController
class Auth {
    private final JdbcTemplate db;
    private final BCryptPasswordEncoder passwords;
    private final JwtEncoder encoder;
    private final String fakeHash;
    private final FleetAccountPolicy policy;

    Auth(JdbcTemplate db, BCryptPasswordEncoder passwords, JwtEncoder encoder, FleetAccountPolicy policy) {
        this.db = db;
        this.passwords = passwords;
        this.encoder = encoder;
        this.policy = policy;
        fakeHash = passwords.encode(java.util.UUID.randomUUID().toString());
    }

    record Login(String email, String password) {}

    @PostMapping("/api/login")
    Map<String, String> login(@RequestBody Login body) {
        if (body.email() == null || body.password() == null || body.password().getBytes(StandardCharsets.UTF_8).length > 72) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);
        }
        var users = db.queryForList("SELECT id,organization_id,email,password_hash,enabled,role,session_version FROM users WHERE lower(email) = lower(?)", body.email());
        var user = users.isEmpty() ? Map.<String, Object>of() : users.getFirst();
        boolean valid = passwords.matches(body.password(), (String) user.getOrDefault("password_hash", fakeHash));
        if (!valid || !Boolean.TRUE.equals(user.get("enabled")) || !policy.accountAllowed((String) user.get("email"))
                || !policy.passwordAllowed(body.password())) throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);
        var claims = JwtClaimsSet.builder().subject((String) user.get("email"))
            .issuedAt(Instant.now()).expiresAt(Instant.now().plusSeconds(3600))
            .claim("org", user.get("organization_id")).claim("role", user.get("role"))
            .claim("uid", user.get("id")).claim("sv",user.get("session_version")).build();
        return Map.of("token", encoder.encode(JwtEncoderParameters.from(
            JwsHeader.with(MacAlgorithm.HS256).build(), claims)).getTokenValue(), "role", (String) user.get("role"),
            "accountId", user.get("id").toString(), "organizationId", (String) user.get("organization_id"));
    }
}
