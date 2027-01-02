package ie.fleettrack;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.autoconfigure.data.redis.RedisAutoConfiguration;
import org.springframework.boot.autoconfigure.data.redis.RedisRepositoriesAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.*;
import org.flywaydb.core.Flyway;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.EnableTransactionManagement;

import javax.sql.DataSource;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.TimeUnit;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

/** Real HTTP/security/controllers, transactions and migration on an isolated local PostgreSQL schema. */
@EnabledIfEnvironmentVariable(named="FLEET_ACCOUNT_TEST_JDBC_URL", matches="jdbc:postgresql://(127\\.0\\.0\\.1|localhost):[0-9]+/[A-Za-z0-9_-]+")
@SpringBootTest(classes=AccountRevisionHttpTest.App.class,webEnvironment=SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties={"FLEET_JWT_SECRET=synthetic-fixture-jwt-key-0123456789012345","spring.flyway.enabled=false","management.health.redis.enabled=false"})
class AccountRevisionHttpTest {
    private static final String PASSWORD="synthetic-account-password";
    @LocalServerPort int port;
    @org.springframework.beans.factory.annotation.Autowired Fixture fixture;
    private final ObjectMapper json=new ObjectMapper();
    private final HttpClient http=HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    @Configuration
    @EnableAutoConfiguration(exclude={RedisAutoConfiguration.class,RedisRepositoriesAutoConfiguration.class})
    @EnableTransactionManagement
    @Import({SecurityConfiguration.class,Auth.class,AccountAccess.class,Administration.class})
    static class App {
        @Bean Fixture fixture(BCryptPasswordEncoder bcrypt) throws Exception {return new Fixture(bcrypt);}
        @Bean DataSource dataSource(Fixture fixture){return fixture.datasource;}
        @Bean JdbcTemplate jdbcTemplate(Fixture fixture){return fixture.db;}
        @Bean PlatformTransactionManager transactionManager(Fixture fixture){return new DataSourceTransactionManager(fixture.datasource);}
        @Bean FleetAccountPolicy policy(){return new FleetAccountPolicy("demo","test","","","","");}
        @Bean Tracking tracking(Fixture fixture){return new Tracking(fixture.db,new ObjectMapper(),"http://127.0.0.1:9");}
        @Bean TelemetryInbox inbox(){return mock(TelemetryInbox.class);}
    }

    static class Fixture implements AutoCloseable {
        final JdbcTemplate admin,db;
        final DriverManagerDataSource datasource;
        final String schema="fleet_account_"+UUID.randomUUID().toString().replace("-","");
        Fixture(BCryptPasswordEncoder bcrypt) throws Exception {
            String url=System.getenv("FLEET_ACCOUNT_TEST_JDBC_URL"),user=System.getenv().getOrDefault("FLEET_ACCOUNT_TEST_PGUSER","postgres"),
                password=System.getenv().getOrDefault("FLEET_ACCOUNT_TEST_PGPASSWORD","");
            admin=new JdbcTemplate(new DriverManagerDataSource(url,user,password));
            admin.execute("CREATE SCHEMA "+schema);
            datasource=new DriverManagerDataSource(url+"?currentSchema="+schema,user,password);
            db=new JdbcTemplate(datasource);
            try {
                // Rehearse a full PostgreSQL/PostGIS upgrade from V39 with live
                // synthetic rows; default values must not change existing sessions.
                Flyway.configure().dataSource(datasource).schemas(schema).defaultSchema(schema)
                    .target("39").load().migrate();
                db.update("INSERT INTO organizations(id,name) VALUES ('local','Synthetic local'),('other','Synthetic other')");
                String hash=bcrypt.encode(PASSWORD);
                for(String email:List.of("first@example.test","second@example.test","external@example.test","target@example.test","driver@example.test")){
                    db.update("INSERT INTO users(organization_id,email,password_hash,role,name) VALUES(?,?,?,?,?)",
                        email.startsWith("external")?"other":"local",email,hash,
                        email.startsWith("target")||email.startsWith("driver")?"DRIVER":"ADMIN",email);
                }
                var before=db.queryForList("""
                    SELECT id,organization_id,email,password_hash,role,name,enabled,session_version FROM users ORDER BY id
                    """);
                Flyway.configure().dataSource(datasource).schemas(schema).defaultSchema(schema).load().migrate();
                assertEquals(before,db.queryForList("""
                    SELECT id,organization_id,email,password_hash,role,name,enabled,session_version FROM users ORDER BY id
                    """));
            }catch(Exception e){close();throw e;}
        }
        @Override public void close(){admin.execute("DROP SCHEMA "+schema+" CASCADE");}
    }

    private HttpRequest request(String method,String path,String token,Map<String,?> body) throws Exception {
        var builder=HttpRequest.newBuilder(URI.create("http://127.0.0.1:"+port+"/api"+path)).timeout(Duration.ofSeconds(10));
        if(token!=null)builder.header("Authorization","Bearer "+token);
        if(body!=null)builder.header("Content-Type","application/json");
        return builder.method(method,body==null?HttpRequest.BodyPublishers.noBody():HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body))).build();
    }
    private HttpResponse<String> send(String method,String path,String token,Map<String,?> body,int expected) throws Exception {
        var result=http.send(request(method,path,token,body),HttpResponse.BodyHandlers.ofString());
        assertEquals(expected,result.statusCode(),method+" "+path+" "+result.body());
        return result;
    }
    private String login(String email) throws Exception {
        return json.readTree(send("POST","/login",null,Map.of("email",email,"password",PASSWORD),200).body()).path("token").asText();
    }
    private JsonNode user(String token,long id) throws Exception {
        for(var row:json.readTree(send("GET","/admin/users",token,null,200).body()))if(row.path("id").asLong()==id)return row;
        throw new AssertionError("Fixture user not found: "+id);
    }
    private Map<String,Object> fields(JsonNode snapshot){
        return new HashMap<>(Map.of("email",snapshot.path("email").asText(),"role",snapshot.path("role").asText(),
            "name",snapshot.path("name").asText(),"enabled",snapshot.path("enabled").asBoolean(),
            "accountRevision",snapshot.path("account_revision").asInt()));
    }
    private int auditCount(){return fixture.db.queryForObject("SELECT count(*) FROM audit_logs",Integer.class);}
    private long sessionVersion(long id){return fixture.db.queryForObject("SELECT session_version FROM users WHERE id=?",Long.class,id);}

    @Test void staleAndConcurrentEditorsNeverRestoreCredentialsOrSessions() throws Exception {
        String first=login("first@example.test"),second=login("second@example.test"),external=login("external@example.test"),
            driver=login("driver@example.test"),oldTarget=login("target@example.test");
        long id=Objects.requireNonNull(fixture.db.queryForObject("SELECT id FROM users WHERE email='target@example.test'",Long.class));
        String endpoint="/admin/users/"+id;
        var a=user(first,id);var b=user(second,id);
        assertEquals(0,a.path("account_revision").asInt(-1));
        assertEquals(a,b);
        send("PUT",endpoint,external,fields(a),404);
        send("PUT",endpoint,driver,fields(a),403);
        var missing=fields(a);missing.remove("accountRevision");send("PUT",endpoint,first,missing,400);
        var invalid=fields(a);invalid.put("accountRevision",-1);send("PUT",endpoint,first,invalid,400);
        assertEquals(0,auditCount());

        var disable=fields(b);disable.put("enabled",false);
        send("PUT",endpoint,second,disable,200);
        assertEquals(2,sessionVersion(id));
        send("GET","/admin/users",oldTarget,null,401);
        send("PUT",endpoint,first,fields(a),409); // stale active status
        assertEquals(1,auditCount());
        var disabled=user(first,id);
        assertFalse(disabled.path("enabled").asBoolean());
        assertEquals(1,disabled.path("account_revision").asInt());

        var renamePromote=fields(disabled);renamePromote.put("email","changed@example.test");
        renamePromote.put("role","ADMIN");
        send("PUT",endpoint,second,renamePromote,200);
        send("PUT",endpoint,first,fields(disabled),409); // stale email and role
        var promoted=user(first,id);
        assertEquals("changed@example.test",promoted.path("email").asText());
        assertEquals("ADMIN",promoted.path("role").asText());
        assertFalse(promoted.path("enabled").asBoolean());
        assertEquals(2,promoted.path("account_revision").asInt());

        // Both HTTP requests intentionally share one pre-edit revision.
        var left=fields(promoted);left.put("name","First editor");
        var right=fields(promoted);right.put("name","Second editor");
        var l=http.sendAsync(request("PUT",endpoint,first,left),HttpResponse.BodyHandlers.ofString());
        var r=http.sendAsync(request("PUT",endpoint,second,right),HttpResponse.BodyHandlers.ofString());
        assertEquals(List.of(200,409),List.of(l.get(15,TimeUnit.SECONDS).statusCode(),r.get(15,TimeUnit.SECONDS).statusCode()).stream().sorted().toList());
        var winner=user(first,id);
        assertEquals(3,winner.path("account_revision").asInt());
        assertTrue(Set.of("First editor","Second editor").contains(winner.path("name").asText()));
        assertEquals(3,auditCount());
        assertEquals(3,sessionVersion(id)); // name edit is not a token revocation

        send("POST",endpoint+"/revoke-sessions",second,Map.of(),204);
        send("PUT",endpoint,first,fields(winner),409);
        var revoked=user(first,id);assertEquals(4,revoked.path("account_revision").asInt());
        assertEquals(4,sessionVersion(id));
        var duplicate=fields(revoked);duplicate.put("email","external@example.test");
        send("PUT",endpoint,first,duplicate,409);
        assertEquals(revoked,user(first,id)); // duplicate write/trigger rolled back
        assertEquals(4,auditCount());

        fixture.db.update("UPDATE users SET card_photo_revision=? WHERE id=?",UUID.randomUUID(),id);
        assertEquals(4,user(first,id).path("account_revision").asInt()); // unrelated photo
        var enable=fields(revoked);enable.put("enabled",true);
        send("PUT",endpoint,first,enable,200);
        send("GET","/admin/users",oldTarget,null,401);
        String fresh=login("changed@example.test");
        var named=fields(user(first,id));named.put("name","Current");
        send("PUT",endpoint,second,named,200);
        send("GET","/admin/users",fresh,null,200);
        assertEquals(4,sessionVersion(id));
        assertEquals(6,user(first,id).path("account_revision").asInt());

        send("PUT","/admin/users/new",first,Map.of("email","created@example.test","role","DRIVER","password",PASSWORD),200);
        var createdId=Objects.requireNonNull(fixture.db.queryForObject("SELECT id FROM users WHERE email='created@example.test'",Long.class));
        assertEquals(0,user(first,createdId).path("account_revision").asInt(-1));

        // Deleting an account needs the same optimistic precondition as editing.
        String remove="/admin/users/"+createdId;
        var beforeDelete=user(first,createdId);
        int beforeAudit=auditCount();
        send("DELETE",remove,first,null,400);
        send("DELETE",remove+"?accountRevision=-1",first,null,400);
        send("DELETE",remove+"?accountRevision=0",external,null,404);
        send("DELETE",remove+"?accountRevision=0",driver,null,403);
        long firstId=Objects.requireNonNull(fixture.db.queryForObject("SELECT id FROM users WHERE email='first@example.test'",Long.class));
        send("DELETE","/admin/users/"+firstId+"?accountRevision=0",first,null,404);
        assertEquals(beforeAudit,auditCount());

        var changed=fields(beforeDelete);
        changed.put("email","reviewed-delete@example.test");
        changed.put("role","ADMIN");
        send("PUT",remove,second,changed,200);
        send("DELETE",remove+"?accountRevision=0",first,null,409);
        var reviewed=user(first,createdId);
        assertEquals("reviewed-delete@example.test",reviewed.path("email").asText());
        assertEquals("ADMIN",reviewed.path("role").asText());
        assertEquals(beforeAudit+1,auditCount());

        // Concurrent write and delete of exactly one revision: only one wins.
        var rename=fields(reviewed);rename.put("name","Race winner");
        var updateResult=http.sendAsync(request("PUT",remove,second,rename),HttpResponse.BodyHandlers.ofString());
        var deleteResult=http.sendAsync(request("DELETE",remove+"?accountRevision=1",first,null),HttpResponse.BodyHandlers.ofString());
        int updateStatus=updateResult.get(15,TimeUnit.SECONDS).statusCode();
        int deleteStatus=deleteResult.get(15,TimeUnit.SECONDS).statusCode();
        assertTrue((updateStatus==200 && deleteStatus==409)||(updateStatus==404&&deleteStatus==200),
            "Only one account action may win: "+updateStatus+", "+deleteStatus);
        assertEquals(beforeAudit+2,auditCount());
        if (updateStatus==200) {
            assertEquals("Race winner",user(first,createdId).path("name").asText());
            send("DELETE",remove+"?accountRevision=2",first,null,200);
        }
        assertEquals(0,fixture.db.queryForObject("SELECT count(*) FROM users WHERE id=?",Integer.class,createdId));
        send("DELETE",remove+"?accountRevision=2",first,null,404);
    }
}
