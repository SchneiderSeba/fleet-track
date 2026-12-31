package ie.fleettrack;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** Explicit localhost-only fixture; no real records, no PostGIS writes or production credentials. */
@EnabledIfEnvironmentVariable(named="FLEET_MYADMIN_TEST_JDBC_URL",matches="jdbc:postgresql://(127\\.0\\.0\\.1|localhost):[0-9]+/[A-Za-z0-9_-]+")
class TelemetryInboxMetricsPostgresTest {
    private final ObjectMapper json=new ObjectMapper().findAndRegisterModules();
    private ObjectNode valid()throws Exception{return (ObjectNode)json.readTree("""
        {"valid":true,"fixTime":"2026-12-18T16:30:00+02:00","latitude":53.35,"longitude":-6.27,
         "speed":10,"course":90,"attributes":{"fleetSequence":25.0}}
        """);}
    @Test void committedUniqueIngressAndQuarantineOnly()throws Exception{
        String base=System.getenv("FLEET_MYADMIN_TEST_JDBC_URL"),user=System.getenv().getOrDefault("FLEET_MYADMIN_TEST_PGUSER","postgres"),
            password=System.getenv().getOrDefault("FLEET_MYADMIN_TEST_PGPASSWORD","");
        String schema="fleet_metrics_"+UUID.randomUUID().toString().replace("-","");
        var admin=new JdbcTemplate(new DriverManagerDataSource(base,user,password));
        admin.execute("CREATE SCHEMA "+schema);
        try{
            var datasource=new DriverManagerDataSource(base+"?currentSchema="+schema,user,password);
            var db=new JdbcTemplate(datasource);var tx=new TransactionTemplate(new DataSourceTransactionManager(datasource));
            db.execute("CREATE TABLE devices(id text PRIMARY KEY)");
            db.execute("""
                CREATE TABLE telemetry_inbox(device_id text NOT NULL,event_id text NOT NULL,payload jsonb NOT NULL,
                    normalized_payload jsonb,delivered_at timestamptz NOT NULL DEFAULT clock_timestamp(),
                    processed_at timestamptz,rejected_at timestamptz,failure_reason text,attempts int NOT NULL DEFAULT 0,
                    last_attempt_at timestamptz,next_attempt_at timestamptz NOT NULL DEFAULT now(),
                    PRIMARY KEY(device_id,event_id))
                """);
            db.update("INSERT INTO devices VALUES ('synthetic-tracker')");
            var t=new MyAdminTelemetry(MyAdminTelemetry.Config.parse(Map.of("MYADMIN_TELEMETRY_ENABLED","true",
                "MYADMIN_TELEMETRY_READ_TOKEN","synthetic-fleet-token-0123456789012345","MYADMIN_TELEMETRY_ENVIRONMENT","test")),System::nanoTime);
            var inbox=new TelemetryInbox(db,mock(StringRedisTemplate.class, RETURNS_DEEP_STUBS),tx,json,t);
            var valid=valid();var invalid=valid.deepCopy().put("latitude",91);
            tx.executeWithoutResult(status->{inbox.receive("synthetic-tracker","rolled-back",valid);status.setRollbackOnly();});
            assertEquals(0,metric(t,"gps_positions_received"));
            tx.executeWithoutResult(status->inbox.receive("synthetic-tracker","valid",valid));
            tx.executeWithoutResult(status->inbox.receive("synthetic-tracker","valid",valid));
            tx.executeWithoutResult(status->inbox.receive("unknown-device","unknown",valid));
            assertEquals(1,metric(t,"gps_positions_received"));assertEquals(0,metric(t,"gps_positions_discarded"));
            tx.executeWithoutResult(status->inbox.receive("synthetic-tracker","invalid",invalid));
            tx.executeWithoutResult(status->inbox.receive("synthetic-tracker","invalid",invalid));
            assertEquals(2,metric(t,"gps_positions_received"));assertEquals(1,metric(t,"gps_positions_discarded"));
            // Mark fixture valid event processed; its actual persistence path is untouched by this change.
            db.update("UPDATE telemetry_inbox SET processed_at=now() WHERE event_id='valid'");
            // A legacy pending invalid payload is rejected by the existing drain transaction.
            db.update("INSERT INTO telemetry_inbox(device_id,event_id,payload) VALUES ('synthetic-tracker','legacy-invalid','{}'::jsonb)");
            inbox.drain();inbox.drain();
            assertEquals(2,metric(t,"gps_positions_received"));assertEquals(2,metric(t,"gps_positions_discarded"));
            assertEquals(2,db.queryForObject("SELECT count(*) FROM telemetry_inbox WHERE rejected_at IS NOT NULL",Integer.class));
            assertFalse(t.snapshot().toString().contains("synthetic-tracker"));assertFalse(t.snapshot().toString().contains("legacy-invalid"));
        }finally{admin.execute("DROP SCHEMA "+schema+" CASCADE");}
    }
    private long metric(MyAdminTelemetry t,String metric){return ((Number)((Map<?,?>)t.snapshot().get("metrics")).get(metric)).longValue();}
}
