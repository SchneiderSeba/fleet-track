package ie.fleettrack;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.actuate.autoconfigure.security.servlet.ManagementWebSecurityAutoConfiguration;
import org.springframework.boot.autoconfigure.jdbc.DataSourceAutoConfiguration;
import org.springframework.boot.autoconfigure.data.redis.RedisAutoConfiguration;
import org.springframework.boot.autoconfigure.data.redis.RedisRepositoriesAutoConfiguration;
import org.springframework.boot.autoconfigure.security.servlet.SecurityAutoConfiguration;
import org.springframework.boot.autoconfigure.security.oauth2.resource.servlet.OAuth2ResourceServerAutoConfiguration;
import org.springframework.boot.autoconfigure.security.servlet.SecurityFilterAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** Real embedded Tomcat and the production WebSocket handler with synthetic auth/revisions. */
@SpringBootTest(classes=LiveUpdatesHttpIntegrationTest.App.class,
    webEnvironment=SpringBootTest.WebEnvironment.RANDOM_PORT)
class LiveUpdatesHttpIntegrationTest {
    @LocalServerPort int port;
    @Autowired LiveUpdates live;
    @Autowired AtomicLong revision;
    @Autowired AtomicBoolean revoked;

    @Configuration
    @EnableAutoConfiguration(exclude={DataSourceAutoConfiguration.class,RedisAutoConfiguration.class,
        RedisRepositoriesAutoConfiguration.class,SecurityAutoConfiguration.class,SecurityFilterAutoConfiguration.class,
        OAuth2ResourceServerAutoConfiguration.class,ManagementWebSecurityAutoConfiguration.class})
    @Import(LiveUpdates.class)
    static class App {
        @Bean AtomicLong revision(){return new AtomicLong();}
        @Bean AtomicBoolean revoked(){return new AtomicBoolean();}
        @Bean JwtDecoder decoder(){
            return value->Jwt.withTokenValue(value).header("alg","HS256").subject(value)
                .issuedAt(Instant.now()).expiresAt(Instant.now().plusSeconds(120))
                .claim("role","ADMIN").claim("org",value.startsWith("alpha")?"alpha":"beta").build();
        }
        @Bean AccountAccess accounts(AtomicBoolean revoked){
            var accounts=mock(AccountAccess.class);
            when(accounts.current(any(Jwt.class))).thenReturn(true);
            when(accounts.current(anyCollection())).thenAnswer(i->{
                var allowed=new HashSet<Jwt>(i.<Collection<Jwt>>getArgument(0));
                if (revoked.get()) allowed.removeIf(t->t.getSubject().equals("alpha-revoke"));
                return allowed;
            });
            return accounts;
        }
        @Bean NamedParameterJdbcTemplate db(AtomicLong revision)throws Exception{
            var db=mock(NamedParameterJdbcTemplate.class);
            doAnswer(i->{
                var orgs=(Set<?>)i.<Map<String,Object>>getArgument(1).get("orgs");
                if (orgs.contains("alpha") && revision.get()>0) {
                    var rs=mock(java.sql.ResultSet.class);
                    when(rs.getString(1)).thenReturn("alpha");
                    when(rs.getString(2)).thenReturn("history");
                    when(rs.getString(3)).thenReturn("fixture-device");
                    when(rs.getLong(4)).thenReturn(revision.get());
                    i.<RowCallbackHandler>getArgument(2).processRow(rs);
                }
                return null;
            }).when(db).query(anyString(),anyMap(),any(RowCallbackHandler.class));
            return db;
        }
    }

    private static final class Listener implements WebSocket.Listener {
        final LinkedBlockingQueue<String> text=new LinkedBlockingQueue<>();
        final CompletableFuture<Integer> closed=new CompletableFuture<>();
        final StringBuilder fragmented=new StringBuilder();
        @Override public void onOpen(WebSocket ws){ws.request(1);}
        @Override public CompletionStage<?> onText(WebSocket ws,CharSequence data,boolean last) {
            fragmented.append(data);
            if(last) {text.add(fragmented.toString());fragmented.setLength(0);}
            ws.request(1);return null;
        }
        @Override public CompletionStage<?> onClose(WebSocket ws,int status,String reason){closed.complete(status);return null;}
        @Override public void onError(WebSocket ws,Throwable e){closed.completeExceptionally(e);}
    }

    private record Connected(WebSocket socket,Listener listener) implements AutoCloseable {
        @Override public void close(){socket.abort();}
    }
    private Connected connect(String token)throws Exception{
        var listener=new Listener();
        var ws=HttpClient.newHttpClient().newWebSocketBuilder()
            .buildAsync(URI.create("ws://127.0.0.1:"+port+"/ws"),listener).get(5,TimeUnit.SECONDS);
        ws.sendText(token,true).get(5,TimeUnit.SECONDS);
        return new Connected(ws,listener);
    }
    private void waitReady(Connected client)throws Exception{
        long end=System.nanoTime()+TimeUnit.SECONDS.toNanos(5);
        while(System.nanoTime()<end){
            live.refresh();
            var text=client.listener.text.poll(50,TimeUnit.MILLISECONDS);
            if(text!=null){assertEquals("ready",new ObjectMapper().readTree(text).path("type").asText());return;}
        }
        fail("No ready marker from the real Tomcat session");
    }

    @Test void realUpgradeRejectsFullPeerEvenWithForgedForwardingHeaders()throws Exception{
        var pending=new ArrayList<Connected>();
        var http=HttpClient.newHttpClient();
        var uri=URI.create("ws://127.0.0.1:"+port+"/ws");
        try(var active=connect("beta-already-active")){
            waitReady(active);
            for (int i=0;i<8;i++) {
                var listener=new Listener();
                var ws=http.newWebSocketBuilder().header("X-Forwarded-For","192.0.2."+i)
                    .buildAsync(uri,listener).get(2,TimeUnit.SECONDS);
                pending.add(new Connected(ws,listener));
            }
            var error=assertThrows(ExecutionException.class,()->http.newWebSocketBuilder()
                .header("X-Forwarded-For","198.51.100.10").buildAsync(uri,new Listener()).get(2,TimeUnit.SECONDS));
            var handshake=assertInstanceOf(java.net.http.WebSocketHandshakeException.class,error.getCause());
            assertEquals(429,handshake.getResponse().statusCode());

            var first=pending.getFirst();
            first.socket.sendText("alpha-promote",true).get(2,TimeUnit.SECONDS);
            waitReady(first);
            try(var recovered=connect("beta-recovered")){
                waitReady(recovered);
            }
            revision.incrementAndGet();
            live.refresh();
            var text=first.listener.text.poll(2,TimeUnit.SECONDS);
            assertNotNull(text);
            assertEquals("change",new ObjectMapper().readTree(text).path("type").asText());
        } finally {pending.forEach(Connected::close);}
    }

    @Test void actualWebSocketKeepsProtocolAndRevocationAcrossReconnect()throws Exception{
        try(var a=connect("alpha-revoke");var b=connect("beta-admin")){
            waitReady(a); waitReady(b);
            revision.incrementAndGet(); live.refresh();
            var change=new ObjectMapper().readTree(Objects.requireNonNull(a.listener.text.poll(2,TimeUnit.SECONDS)));
            assertEquals("change",change.path("type").asText());
            assertEquals("history",change.path("topics").get(0).asText());
            assertEquals("fixture-device",change.path("devices").get(0).asText());
            assertNull(b.listener.text.poll(100,TimeUnit.MILLISECONDS));
            revoked.set(true);live.refresh();
            assertEquals(1008,a.listener.closed.get(2,TimeUnit.SECONDS));
            try(var replacement=connect("alpha-new")){
                waitReady(replacement);
                revision.incrementAndGet();live.refresh();
                assertEquals("change",new ObjectMapper().readTree(Objects.requireNonNull(
                    replacement.listener.text.poll(2,TimeUnit.SECONDS))).path("type").asText());
            }
        }
    }
}
