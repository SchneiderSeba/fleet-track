package ie.fleettrack;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.*;
import jakarta.servlet.http.*;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import java.io.IOException;

/** Exact internal machine endpoint; no cookie authorization, tenant scope or database calls. */
@Component @Order(Ordered.HIGHEST_PRECEDENCE+5)
public final class TelemetryReadFilter extends OncePerRequestFilter {
    private final MyAdminTelemetry telemetry;private final ObjectMapper json;
    public TelemetryReadFilter(MyAdminTelemetry telemetry,ObjectMapper json){this.telemetry=telemetry;this.json=json;}
    @Override protected boolean shouldNotFilter(HttpServletRequest request){
        return !"/internal/telemetry".equals(request.getRequestURI().substring(request.getContextPath().length()));
    }
    @Override protected void doFilterInternal(HttpServletRequest request,HttpServletResponse response,FilterChain chain)throws IOException{
        response.setHeader("Cache-Control","private, no-store");
        response.setHeader("X-Content-Type-Options","nosniff");
        if(!telemetry.enabled()||!"GET".equals(request.getMethod())||request.getQueryString()!=null){response.setStatus(404);return;}
        if(!telemetry.authorized(request.getHeader("Authorization"))){response.setStatus(401);return;}
        response.setStatus(200);response.setContentType("application/json");json.writeValue(response.getOutputStream(),telemetry.snapshot());
    }
}
