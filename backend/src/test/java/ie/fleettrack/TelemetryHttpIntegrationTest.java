package ie.fleettrack;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.autoconfigure.jdbc.DataSourceAutoConfiguration;
import org.springframework.boot.autoconfigure.data.redis.RedisAutoConfiguration;
import org.springframework.boot.autoconfigure.data.redis.RedisRepositoriesAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.*;
import org.springframework.web.bind.annotation.*;
import java.net.URI;
import java.net.http.*;
import java.util.Map;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

/** Real servlet server with the production OAuth chain; all business services are synthetic. */
@SpringBootTest(classes=TelemetryHttpIntegrationTest.App.class,webEnvironment=SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties={"FLEET_JWT_SECRET=synthetic-fixture-jwt-key-0123456789012345","management.health.redis.enabled=false"})
class TelemetryHttpIntegrationTest {
    private static final String TOKEN="synthetic-fleet-token-0123456789012345";
    @LocalServerPort int port;
    @Configuration
    @EnableAutoConfiguration(exclude={DataSourceAutoConfiguration.class,RedisAutoConfiguration.class,RedisRepositoriesAutoConfiguration.class})
    @Import({SecurityConfiguration.class,TelemetryReadFilter.class,TelemetryFilter.class,FixtureRoutes.class})
    static class App {
        @Bean MyAdminTelemetry telemetry(){return new MyAdminTelemetry(MyAdminTelemetry.Config.parse(Map.of(
            "MYADMIN_TELEMETRY_ENABLED","true","MYADMIN_TELEMETRY_READ_TOKEN",TOKEN,"MYADMIN_TELEMETRY_ENVIRONMENT","test")),System::nanoTime);}
        @Bean AccountAccess accounts(){return mock(AccountAccess.class);}
    }
    @RestController static class FixtureRoutes {
        @GetMapping("/api/vehicles/{id}/history") Map<String,String> vehicle(){return Map.of("synthetic","not-authorized");}
        @PostMapping("/internal/traccar") Map<String,String> traccar(@RequestHeader("X-Fleet-Key") String key){return Map.of("synthetic",key);}
    }
    private HttpResponse<String> send(String method,String path,String token)throws Exception{
        var request=HttpRequest.newBuilder(URI.create("http://127.0.0.1:"+port+path));
        if(token!=null)request.header("Authorization","Bearer "+token);
        return HttpClient.newHttpClient().send(request.method(method,HttpRequest.BodyPublishers.noBody()).build(),HttpResponse.BodyHandlers.ofString());
    }
    @Test void machineBearerWorksOnlyOnExactReadEndpoint()throws Exception{
        assertEquals(401,send("GET","/internal/telemetry",null).statusCode());
        assertEquals(404,send("POST","/internal/telemetry",TOKEN).statusCode());
        assertEquals(404,send("GET","/internal/telemetry?token=bogus",TOKEN).statusCode());
        var first=send("GET","/internal/telemetry",TOKEN);assertEquals(200,first.statusCode());
        var json=new ObjectMapper();var a=json.readTree(first.body());assertEquals("fleettrack",a.path("application").asText());
        // This token is deliberately not a JWT or an X-Fleet-Key; no business endpoint can use it.
        assertEquals(401,send("GET","/api/vehicles/private-fixture/history",TOKEN).statusCode());
        assertEquals(401,send("POST","/internal/traccar",TOKEN).statusCode());
        var b=json.readTree(send("GET","/internal/telemetry",TOKEN).body());
        assertEquals(a.path("instance_id"),b.path("instance_id"));
        assertEquals(a.path("metrics").path("requests_total").asInt()+2,b.path("metrics").path("requests_total").asInt());
        assertFalse(b.toString().contains("private-fixture"));
    }
}
