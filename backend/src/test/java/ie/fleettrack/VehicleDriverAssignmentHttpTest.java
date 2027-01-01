package ie.fleettrack;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.autoconfigure.data.redis.RedisAutoConfiguration;
import org.springframework.boot.autoconfigure.data.redis.RedisRepositoriesAutoConfiguration;
import org.springframework.boot.autoconfigure.flyway.FlywayAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.*;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.transaction.support.TransactionTemplate;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

/** Real HTTP, JWT authorization, JDBC and transactions in an isolated localhost schema. */
@EnabledIfEnvironmentVariable(named="FLEET_DRIVER_TEST_JDBC_URL",matches="jdbc:postgresql://(127\\.0\\.0\\.1|localhost):[0-9]+/[A-Za-z0-9_-]+")
@SpringBootTest(classes=VehicleDriverAssignmentHttpTest.App.class,webEnvironment=SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties={"FLEET_JWT_SECRET=synthetic-fixture-jwt-key-0123456789012345", "spring.mvc.problemdetails.enabled=true",
        "management.health.redis.enabled=false"})
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class VehicleDriverAssignmentHttpTest {
    private static final String SCHEMA="vehicle_driver_"+UUID.randomUUID().toString().replace("-","");
    private static final String ORG="synthetic-org", OTHER="synthetic-external";
    private static DriverManagerDataSource adminDataSource() {
        return new DriverManagerDataSource(System.getenv("FLEET_DRIVER_TEST_JDBC_URL"),
            System.getenv().getOrDefault("FLEET_DRIVER_TEST_PGUSER","postgres"),
            System.getenv().getOrDefault("FLEET_DRIVER_TEST_PGPASSWORD",""));
    }
    @Configuration
    @EnableAutoConfiguration(exclude={FlywayAutoConfiguration.class,RedisAutoConfiguration.class,RedisRepositoriesAutoConfiguration.class})
    @EnableTransactionManagement
    @Import({SecurityConfiguration.class, AccountAccess.class, Administration.class})
    static class App {
        @Bean DataSource dataSource() {
            var admin=adminDataSource(); new JdbcTemplate(admin).execute("CREATE SCHEMA "+SCHEMA);
            return new DriverManagerDataSource(admin.getUrl()+"?currentSchema="+SCHEMA+"&ApplicationName="+SCHEMA,
                admin.getUsername(), admin.getPassword());
        }
        @Bean FleetAccountPolicy policy(){return new FleetAccountPolicy("demo","", "fixture", "fixture", "fixture", "");}
        @Bean Tracking tracking(){return mock(Tracking.class);}
        @Bean TelemetryInbox inbox(){return mock(TelemetryInbox.class);}
    }
    @Autowired JdbcTemplate db;
    @Autowired TransactionTemplate tx;
    @Autowired JwtEncoder encoder;
    @LocalServerPort int port;
    private final HttpClient http=HttpClient.newHttpClient();
    private final ObjectMapper json=new ObjectMapper();

    @BeforeAll void schema() {
        db.execute("CREATE TABLE organizations(id text PRIMARY KEY)");
        db.execute("""
            CREATE TABLE users(id bigint PRIMARY KEY,organization_id text NOT NULL,email text UNIQUE NOT NULL,
                password_hash text NOT NULL,role text NOT NULL,name text,enabled boolean NOT NULL,
                session_version bigint NOT NULL DEFAULT 1,account_revision integer NOT NULL DEFAULT 0)
            """);
        db.execute("""
            CREATE TABLE vehicles(organization_id text NOT NULL,id text NOT NULL,name text NOT NULL,fleet_id text,
                driver_user_id bigint REFERENCES users(id),registration text,make text,model text,PRIMARY KEY(organization_id,id))
            """);
        db.execute("""
            CREATE TABLE phone_vehicle_links(organization_id text NOT NULL,device_id text NOT NULL,vehicle_id text NOT NULL,
                driver_user_id bigint NOT NULL,linked_at timestamptz NOT NULL DEFAULT now(),unlinked_at timestamptz)
            """);
    }
    @AfterAll void dropSchema(){new JdbcTemplate(adminDataSource()).execute("DROP SCHEMA "+SCHEMA+" CASCADE");}
    @BeforeEach void fixture(){
        db.execute("TRUNCATE phone_vehicle_links,vehicles,users,organizations");
        db.update("INSERT INTO organizations VALUES (?),(?)",ORG,OTHER);
        account(1,ORG,"ADMIN",true); account(2,ORG,"DRIVER",true); account(3,ORG,"DRIVER",false);
        account(4,ORG,"DRIVER",true); account(11,OTHER,"ADMIN",true); account(12,OTHER,"DRIVER",true);
        db.update("INSERT INTO vehicles(organization_id,id,name,driver_user_id) VALUES (?,?,?,?),(?,?,?,?),(?,?,?,?)",
            ORG,"old","Existing",3L,ORG,"active","Active",2L,OTHER,"old","External",12L);
        db.update("INSERT INTO phone_vehicle_links(organization_id,device_id,vehicle_id,driver_user_id) VALUES (?,?,?,?)",ORG,"phone-fixture","active",2L);
    }
    private static String email(long id){return "fixture-"+id+"@example.invalid";}
    private void account(long id,String org,String role,boolean enabled){
        db.update("INSERT INTO users(id,organization_id,email,password_hash,role,name,enabled) VALUES (?,?,?,?,?,?,?)",
            id,org,email(id),"synthetic",role,"Fixture "+id,enabled);
    }
    private String token(long id,String org,String role){
        var claims=JwtClaimsSet.builder().subject(email(id)).issuedAt(Instant.now()).expiresAt(Instant.now().plusSeconds(120))
            .claim("org",org).claim("role",role).claim("uid",id).claim("sv",1L).build();
        return encoder.encode(JwtEncoderParameters.from(JwsHeader.with(MacAlgorithm.HS256).build(),claims)).getTokenValue();
    }
    private HttpRequest request(String path,String token,String body){
        var builder=HttpRequest.newBuilder(URI.create("http://127.0.0.1:"+port+"/api/admin/"+path))
            .header("Authorization","Bearer "+token).timeout(java.time.Duration.ofSeconds(15));
        return body==null?builder.GET().build():builder.header("Content-Type","application/json")
            .PUT(HttpRequest.BodyPublishers.ofString(body)).build();
    }
    private HttpResponse<String> send(String path,String token,String body)throws Exception{
        return http.send(request(path,token,body),HttpResponse.BodyHandlers.ofString());
    }
    private HttpResponse<String> assign(String id,Long driver)throws Exception{
        return send("vehicles/"+id,token(1,ORG,"ADMIN"),vehicleBody(driver));
    }
    private static String vehicleBody(Long driver){return "{\"name\":\"Changed fixture\",\"driverUserId\":"+driver+"}";}
    private Long assigned(String org,String id){return db.queryForObject("SELECT driver_user_id FROM vehicles WHERE organization_id=? AND id=?",Long.class,org,id);}
    private long vehicles(String id){return db.queryForObject("SELECT count(*) FROM vehicles WHERE organization_id=? AND id=?",Long.class,ORG,id);}

    @Test void newAndChangedAssignmentsRequireActiveDriver()throws Exception{
        var list=json.readTree(send("drivers",token(1,ORG,"ADMIN"),null).body());
        assertEquals(2,list.size()); assertFalse(list.toString().contains(email(3)));
        var rejected=assign("new",3L);
        assertEquals(409,rejected.statusCode()); assertTrue(rejected.body().contains("Choose an active driver or Unassigned"));
        assertEquals(0,vehicles("new"));
        assertEquals(409,assign("active",3L).statusCode()); assertEquals(2L,assigned(ORG,"active"));
        assertEquals(200,assign("new",4L).statusCode()); assertEquals(4L,assigned(ORG,"new"));
        assertEquals(200,assign("active",4L).statusCode()); assertEquals(4L,assigned(ORG,"active"));
    }
    @Test void preservingExistingDisabledAssignmentAndUnassignAreAllowed()throws Exception{
        assertEquals(200,assign("old",3L).statusCode()); assertEquals(3L,assigned(ORG,"old"));
        assertEquals("Changed fixture",db.queryForObject("SELECT name FROM vehicles WHERE organization_id=? AND id='old'",String.class,ORG));
        assertEquals(200,assign("old",null).statusCode()); assertNull(assigned(ORG,"old"));
        // A stale form that still contains the historical driver cannot restore it.
        assertEquals(409,assign("old",3L).statusCode()); assertNull(assigned(ORG,"old"));
        assertEquals(12L,assigned(OTHER,"old"));
    }
    @Test void accessAndScopeAreUnchanged()throws Exception{
        assertEquals(400,assign("new",12L).statusCode());
        assertEquals(400,assign("new",1L).statusCode());
        assertEquals(400,assign("new",999L).statusCode());
        assertEquals(403,send("vehicles/new",token(2,ORG,"DRIVER"),vehicleBody(2L)).statusCode());
        assertEquals(400,send("vehicles/old",token(11,OTHER,"ADMIN"),vehicleBody(2L)).statusCode());
        assertEquals(0,vehicles("new")); assertEquals(12L,assigned(OTHER,"old"));
    }
    @Test void disableAfterAssignmentClosesPhoneAssociationButRetainsHistory()throws Exception{
        var disable=send("users/2",token(1,ORG,"ADMIN"),
            json.writeValueAsString(Map.of("email",email(2),"role","DRIVER","enabled",false,"accountRevision",0)));
        assertEquals(200,disable.statusCode());
        assertEquals(2L,assigned(ORG,"active"));
        assertEquals(1L,db.queryForObject("SELECT count(*) FROM phone_vehicle_links WHERE device_id='phone-fixture' AND unlinked_at IS NOT NULL",Long.class));
        assertEquals(200,assign("active",2L).statusCode());
        assertEquals(409,assign("new",2L).statusCode());
        assertEquals(200,assign("active",null).statusCode());
        assertEquals(1L,db.queryForObject("SELECT count(*) FROM phone_vehicle_links WHERE device_id='phone-fixture'",Long.class));
    }
    @Test void concurrentDisableWinsBeforeAssignmentValidation()throws Exception{
        var req=request("vehicles/race",token(1,ORG,"ADMIN"),vehicleBody(4L));
        var response=new java.util.concurrent.atomic.AtomicReference<java.util.concurrent.CompletableFuture<HttpResponse<String>>>();
        // Hold the same organization lock as Administration.saveUser, update the
        // driver, and prove the competing HTTP write actually waits for commit.
        tx.executeWithoutResult(status->{
            PhoneVehicleLinks.lock(db,ORG);
            db.update("UPDATE users SET enabled=false WHERE id=4 AND organization_id=?",ORG);
            response.set(http.sendAsync(req,HttpResponse.BodyHandlers.ofString()));
            try {
                var monitor=new JdbcTemplate(adminDataSource());
                long until=System.nanoTime()+TimeUnit.SECONDS.toNanos(8);
                boolean waiting=false;
                while(System.nanoTime()<until){
                    waiting=monitor.queryForObject("""
                        SELECT count(*) FROM pg_stat_activity WHERE application_name=? AND wait_event_type='Lock'
                            AND query LIKE '%FOR NO KEY UPDATE%'
                        """,Long.class,SCHEMA)>0;
                    if(waiting)break;
                    Thread.sleep(25);
                }
                assertTrue(waiting,"The assignment request did not reach the organization lock");
                assertFalse(response.get().isDone());
            }catch(InterruptedException e){Thread.currentThread().interrupt();throw new AssertionError(e);}
        });
        assertEquals(409,response.get().get(10,TimeUnit.SECONDS).statusCode());
        assertEquals(0,vehicles("race"));
    }
}
