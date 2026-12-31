package ie.fleettrack;

import jakarta.servlet.*;
import jakarta.servlet.http.*;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.servlet.HandlerMapping;
import java.io.IOException;

/** Capture HTTP result, not the raw URL, queries, bodies, principals or headers. */
@Component @Order(Ordered.HIGHEST_PRECEDENCE+10)
public final class TelemetryFilter extends OncePerRequestFilter {
    private final MyAdminTelemetry telemetry;
    public TelemetryFilter(MyAdminTelemetry telemetry){this.telemetry=telemetry;}
    @Override protected boolean shouldNotFilter(HttpServletRequest request){
        String path=request.getRequestURI().substring(request.getContextPath().length());
        return !telemetry.enabled()||"/internal/telemetry".equals(path)||
            !(path.startsWith("/api/")||path.startsWith("/internal/")||"/actuator/health".equals(path));
    }
    @Override protected void doFilterInternal(HttpServletRequest request,HttpServletResponse response,FilterChain chain)throws ServletException,IOException{
        long start=System.nanoTime();boolean failed=false;
        try{chain.doFilter(request,response);}
        catch(ServletException|IOException|RuntimeException ex){failed=true;throw ex;}
        finally{
            // Spring's server-defined mapping is accepted only against the fixed allowlist.
            Object pattern=request.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE);
            String route=pattern instanceof String value?request.getMethod()+" "+value:"";
            telemetry.request(route,failed?500:response.getStatus(),System.nanoTime()-start);
        }
    }
}
