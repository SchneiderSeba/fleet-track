package ie.fleettrack;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

/** Expiry policy is scoped to the dispatch organization, and never reads document files. */
@RestController
class DispatchCompliance {
    private final JdbcTemplate db;
    private final Tracking tracking;
    DispatchCompliance(JdbcTemplate db, Tracking tracking) { this.db=db; this.tracking=tracking; }
    record Policy(String expired, String unknown) {}
    record Record(String id,String kind,String title,LocalDate expiry) {}
    record Issue(String mode,String state,String subject,String document,LocalDate expiry) {}
    record Result(LocalDate requiredThrough,List<Issue> issues,String acknowledgement) {}
    private static final List<String> MODES=List.of("OFF","WARN","BLOCK");

    @GetMapping("/api/admin/dispatch-compliance")
    Policy read(@AuthenticationPrincipal Jwt jwt) { return policy(jwt.getClaimAsString("org")); }

    @PutMapping("/api/admin/dispatch-compliance")
    @Transactional
    Policy write(@AuthenticationPrincipal Jwt jwt,@RequestBody Policy input) {
        if (input.expired()==null || input.unknown()==null || !MODES.contains(input.expired()) || !MODES.contains(input.unknown()))
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"Select OFF, WARN or BLOCK for both conditions.");
        var org=jwt.getClaimAsString("org");
        if (db.update("UPDATE organizations SET dispatch_expired_documents=?,dispatch_unknown_documents=? WHERE id=?",
                input.expired(),input.unknown(),org)==0) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        tracking.audit(jwt,"change:dispatch-compliance:"+input.expired()+":"+input.unknown());
        return input;
    }

    private Policy policy(String org) {
        return db.query("SELECT dispatch_expired_documents,dispatch_unknown_documents FROM organizations WHERE id=?",
            (r,i)->new Policy(r.getString(1),r.getString(2)),org).stream().findFirst()
            .orElseThrow(()->new ResponseStatusException(HttpStatus.NOT_FOUND));
    }

    Result inspect(String org,Trips.Plan plan) {
        Policy p=policy(org);
        LocalDate today=LocalDate.now(ZoneOffset.UTC);
        LocalDate planned=plan.plannedArrival().atZoneSameInstant(ZoneOffset.UTC).toLocalDate();
        LocalDate through=today.isAfter(planned)?today:planned;
        var issues=new ArrayList<Issue>();
        if (!p.expired().equals("OFF") || !p.unknown().equals("OFF")) {
            for (boolean driver : List.of(true,false)) {
                String subject=driver?"Driver licence":"Vehicle document/permit";
                var records=db.query("""
                    SELECT id::text,kind,title,expires_on FROM fleet_records WHERE organization_id=? AND
                    """+(driver?"user_id=? AND kind='LICENSE'":"vehicle_id=? AND kind IN ('PERMIT','DOCUMENT')")+
                    " ORDER BY id FOR SHARE",(r,i)->new Record(r.getString(1),r.getString(2),r.getString(3),r.getObject(4,LocalDate.class)),
                    org,driver?plan.driverUserId():plan.vehicleId());
                if (records.isEmpty() && !p.unknown().equals("OFF"))
                    issues.add(new Issue(p.unknown(),"MISSING",subject,null,null));
                for (var record:records) {
                    if (record.expiry()==null && !p.unknown().equals("OFF"))
                        issues.add(new Issue(p.unknown(),"UNKNOWN_EXPIRY",subject,record.title(),null));
                    else if (record.expiry()!=null && record.expiry().isBefore(through) && !p.expired().equals("OFF"))
                        issues.add(new Issue(p.expired(),"EXPIRES_BEFORE_REQUIRED_DATE",subject,record.title(),record.expiry()));
                }
            }
        }
        // The acknowledgement binds the exact review to the plan, policy and current issue set.
        String acknowledgement=null;
        if (issues.stream().anyMatch(i->i.mode().equals("WARN"))) {
            try {
                String material=org+"|"+plan.driverUserId()+"|"+plan.vehicleId()+"|"+plan.plannedStart()+"|"+
                    plan.plannedArrival()+"|"+through+"|"+p+"|"+issues;
                acknowledgement=HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(material.getBytes(StandardCharsets.UTF_8)));
            } catch (java.security.NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
        }
        return new Result(through,List.copyOf(issues),acknowledgement);
    }

    void enforce(String org,Trips.Plan plan) {
        var result=inspect(org,plan);
        if (result.issues().stream().anyMatch(i->i.mode().equals("BLOCK")))
            throw new ResponseStatusException(HttpStatus.CONFLICT,"Dispatch blocked by licence/document expiry policy. Review compliance.");
        if (result.acknowledgement()!=null && !result.acknowledgement().equals(plan.complianceAcknowledgement()))
            throw new ResponseStatusException(HttpStatus.CONFLICT,"Review and acknowledge the current dispatch compliance warnings before assigning.");
    }
}
