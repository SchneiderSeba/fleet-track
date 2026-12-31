package ie.fleettrack;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import java.util.*;
import java.util.concurrent.atomic.AtomicLong;
import static org.junit.jupiter.api.Assertions.*;

class MyAdminTelemetryTest {
    private static final String TOKEN="synthetic-fleet-token-0123456789012345";
    private final ObjectMapper json=new ObjectMapper();
    private Map<String,String> env(){return Map.of("MYADMIN_TELEMETRY_ENABLED","true","MYADMIN_TELEMETRY_READ_TOKEN",TOKEN);}
    @Test void onlyExplicitIndependentCredentialAndBoundedWindow(){
        assertNull(MyAdminTelemetry.Config.parse(Map.of()));
        var cfg=MyAdminTelemetry.Config.parse(env());assertNotNull(cfg);assertEquals(60,cfg.interval());
        for(String key:List.of("FLEET_DEVICE_SECRET","FLEET_JWT_SECRET","FLEET_PASSWORD","TRACCAR_PASSWORD")){
            var same=new HashMap<>(env());same.put(key,TOKEN);assertNull(MyAdminTelemetry.Config.parse(same));
        }
        var invalid=new HashMap<>(env());invalid.put("MYADMIN_TELEMETRY_READ_TOKEN","short");assertNull(MyAdminTelemetry.Config.parse(invalid));
        invalid=new HashMap<>(env());invalid.put("MYADMIN_TELEMETRY_LATENCY_WINDOW_SECONDS","5");assertNull(MyAdminTelemetry.Config.parse(invalid));
        invalid.put("MYADMIN_TELEMETRY_LATENCY_WINDOW_SECONDS","300");assertEquals(300,MyAdminTelemetry.Config.parse(invalid).interval());
    }
    private MockHttpServletResponse pull(MyAdminTelemetry telemetry,String method,String auth,String query)throws Exception{
        var req=new MockHttpServletRequest(method,"/internal/telemetry");req.setQueryString(query);
        if(auth!=null)req.addHeader("Authorization",auth);
        var res=new MockHttpServletResponse();
        new TelemetryReadFilter(telemetry,json).doFilter(req,res,(r,s)->fail("Never fall through to JWT or business routes"));
        assertTrue(res.getHeader("Cache-Control").contains("no-store"));return res;
    }
    @Test void exactEndpointAuthAndReadDoesNotResetMetrics()throws Exception{
        var off=new MyAdminTelemetry(null,System::nanoTime);
        assertEquals(404,pull(off,"GET","Bearer "+TOKEN,null).getStatus());
        var time=new AtomicLong(100_000_000_000L);
        var telemetry=new MyAdminTelemetry(MyAdminTelemetry.Config.parse(env()),time::get);
        assertEquals(401,pull(telemetry,"GET",null,null).getStatus());
        assertEquals(401,pull(telemetry,"GET","Bearer wrong-token",null).getStatus());
        assertEquals(404,pull(telemetry,"POST","Bearer "+TOKEN,null).getStatus());
        assertEquals(404,pull(telemetry,"GET","Bearer "+TOKEN,"token=private").getStatus());
        telemetry.request("GET /api/vehicles/{id}/history",200,9_000_000);
        telemetry.request("POST /api/phone/trackers/private-driver/positions",503,500_000_000);
        telemetry.positionIngress(false);telemetry.positionIngress(true);telemetry.positionRejected();
        telemetry.dependency("redis","up");telemetry.dependency("db","down");
        var first=json.readTree(pull(telemetry,"GET","Bearer "+TOKEN,null).getContentAsByteArray());
        var second=json.readTree(pull(telemetry,"GET","Bearer "+TOKEN,null).getContentAsByteArray());
        assertEquals(first.path("instance_id"),second.path("instance_id"));assertNotEquals(first.path("batch_id"),second.path("batch_id"));
        assertEquals("fleettrack",second.path("application").asText());assertEquals("backend",second.path("service").asText());
        assertEquals("cumulative",second.path("counter_mode").asText());
        assertEquals(0,java.time.Instant.parse(second.path("captured_at").asText()).getNano()%1_000_000);
        assertEquals(2,second.path("metrics").path("requests_total").asInt());
        assertEquals(1,second.path("metrics").path("errors_total").asInt());
        assertEquals(2,second.path("metrics").path("gps_positions_received").asInt());
        assertEquals(2,second.path("metrics").path("gps_positions_discarded").asInt());
        assertEquals(1,second.path("routes").size());assertFalse(second.toString().contains("private-driver"));
        assertFalse(second.toString().contains(TOKEN));assertEquals("up",second.path("dependencies").path("redis").asText());
        time.addAndGet(80_000_000_000L);
        var later=json.readTree(pull(telemetry,"GET","Bearer "+TOKEN,null).getContentAsByteArray());
        assertEquals(2,later.path("metrics").path("requests_total").asInt());assertFalse(later.path("metrics").has("latency_p95_ms"));
        assertEquals("unknown",later.path("dependencies").path("redis").asText());assertEquals("unknown",later.path("dependencies").path("db").asText());
        telemetry.request("GET /actuator/health",200,700_000_000_000L);
        var overflow=json.readTree(pull(telemetry,"GET","Bearer "+TOKEN,null).getContentAsByteArray());
        assertEquals(3,overflow.path("metrics").path("requests_total").asInt());
        assertFalse(overflow.path("metrics").has("latency_p99_ms"));assertEquals(0,overflow.path("routes").size());
    }
    @Test void businessInternalEndpointsStillGoThroughExistingSecurityChain()throws Exception{
        var telemetry=new MyAdminTelemetry(MyAdminTelemetry.Config.parse(env()),System::nanoTime);
        var req=new MockHttpServletRequest("POST","/internal/traccar");
        var called=new java.util.concurrent.atomic.AtomicBoolean();
        new TelemetryReadFilter(telemetry,json).doFilter(req,new MockHttpServletResponse(),(r,s)->called.set(true));
        assertTrue(called.get());
    }
}
