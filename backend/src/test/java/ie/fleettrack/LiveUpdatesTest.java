package ie.fleettrack;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.web.socket.*;
import org.springframework.web.socket.adapter.NativeWebSocketSession;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class LiveUpdatesTest {
    private static final Duration QUICK = Duration.ofSeconds(2);
    private record Revision(String org,String topic,String subject,long value) {}
    private final AtomicReference<List<Revision>> revisions=new AtomicReference<>(List.of());
    private final Set<Jwt> revoked=ConcurrentHashMap.newKeySet();
    private final NamedParameterJdbcTemplate db=mock(NamedParameterJdbcTemplate.class);
    private final AccountAccess accounts=mock(AccountAccess.class);
    private final JwtDecoder decoder=mock(JwtDecoder.class);
    private final ObjectMapper json=new ObjectMapper();
    private final LiveUpdates live=new LiveUpdates(decoder,accounts,db,json);

    LiveUpdatesTest() throws Exception {
        when(accounts.current(any(Jwt.class))).thenAnswer(i->!revoked.contains(i.getArgument(0)));
        when(accounts.current(anyCollection())).thenAnswer(i->{
            var result=new HashSet<Jwt>(i.<Collection<Jwt>>getArgument(0));
            result.removeAll(revoked);
            return result;
        });
        doAnswer(i->{
            var orgs=(Set<?>)i.<Map<String,Object>>getArgument(1).get("orgs");
            RowCallbackHandler handler=i.getArgument(2);
            for (Revision r : revisions.get()) if (orgs.contains(r.org)) {
                var rs=mock(java.sql.ResultSet.class);
                when(rs.getString(1)).thenReturn(r.org);
                when(rs.getString(2)).thenReturn(r.topic);
                when(rs.getString(3)).thenReturn(r.subject);
                when(rs.getLong(4)).thenReturn(r.value);
                handler.processRow(rs);
            }
            return null;
        }).when(db).query(anyString(),anyMap(),any(RowCallbackHandler.class));
    }

    private static final class Socket {
        final WebSocketSession session=mock(WebSocketSession.class);
        final CountDownLatch firstWriteStarted=new CountDownLatch(1);
        final CountDownLatch allowFirstWrite=new CountDownLatch(1);
        final CountDownLatch closeStarted=new CountDownLatch(1);
        final CountDownLatch allowClose=new CountDownLatch(1);
        final LinkedBlockingQueue<WebSocketMessage<?>> messages=new LinkedBlockingQueue<>();
        final LinkedBlockingQueue<CloseStatus> closes=new LinkedBlockingQueue<>();
        final AtomicBoolean open=new AtomicBoolean(true);
        final AtomicInteger writes=new AtomicInteger();
        Socket(String id,boolean blockFirst,boolean blockClose,boolean failFirst) throws Exception {
            when(session.getId()).thenReturn(id);
            when(session.isOpen()).thenAnswer(i->open.get());
            doAnswer(i->{
                int count=writes.incrementAndGet();
                if (count==1) {
                    firstWriteStarted.countDown();
                    if (blockFirst && !allowFirstWrite.await(5,TimeUnit.SECONDS)) throw new IOException("fixture late");
                    if (failFirst) throw new IOException("send timeout");
                }
                messages.add(i.getArgument(0));
                return null;
            }).when(session).sendMessage(any());
            doAnswer(i->{
                closeStarted.countDown();
                if (blockClose && !allowClose.await(5,TimeUnit.SECONDS)) throw new IOException("fixture late");
                open.set(false);
                closes.add(i.getArgument(0));
                return null;
            }).when(session).close(any(CloseStatus.class));
        }
        void unblock() { allowFirstWrite.countDown(); allowClose.countDown(); }
    }

    private final List<Socket> sockets=new ArrayList<>();

    private Socket socket(String id, boolean blockFirst, boolean blockClose, boolean failFirst) throws Exception {
        var socket=new Socket(id,blockFirst,blockClose,failFirst);
        sockets.add(socket);
        live.afterConnectionEstablished(socket.session);
        return socket;
    }
    private Jwt authenticate(Socket socket,String org) throws Exception {
        var now=Instant.now();
        Jwt token=Jwt.withTokenValue(socket.session.getId()).header("alg","HS256").subject("fixture@example.invalid")
            .issuedAt(now).expiresAt(now.plusSeconds(60)).claim("org",org).claim("role","ADMIN").build();
        when(decoder.decode(socket.session.getId())).thenReturn(token);
        live.handleTextMessage(socket.session,new TextMessage(socket.session.getId()));
        return token;
    }

    private void refreshQuickly() { assertTimeoutPreemptively(QUICK,live::refresh); }
    private JsonNode text(Socket socket)throws Exception {
        var message=socket.messages.poll(2,TimeUnit.SECONDS);
        assertInstanceOf(TextMessage.class,message);
        return json.readTree(((TextMessage)message).getPayload());
    }
    private void ready(Socket socket)throws Exception { assertEquals("ready",text(socket).path("type").asText()); }
    private void close(Socket socket,CloseStatus status)throws Exception {
        assertEquals(status.getCode(),Objects.requireNonNull(socket.closes.poll(2,TimeUnit.SECONDS)).getCode());
    }
    private Set<String> strings(JsonNode list) {
        var result=new TreeSet<String>();
        list.forEach(item->result.add(item.asText()));
        return result;
    }

    @AfterEach void cleanup() {
        sockets.forEach(Socket::unblock);
        sockets.forEach(s->live.afterConnectionClosed(s.session,CloseStatus.NORMAL));
        live.shutdown();
    }

    @Test void healthyClientsProgressDuringSlowReadyAndPendingChangesUnionWithoutLosingScope() throws Exception {
        var slow=socket("slow",true,false,false); authenticate(slow,"alpha");
        var healthy=socket("healthy",false,false,false); authenticate(healthy,"alpha");
        var outsider=socket("outsider",false,false,false); authenticate(outsider,"beta");
        refreshQuickly();
        assertTrue(slow.firstWriteStarted.await(2,TimeUnit.SECONDS));
        ready(healthy); ready(outsider);

        revisions.set(List.of(new Revision("alpha","history","truck-a",1),new Revision("alpha","vehicles","",1)));
        refreshQuickly();
        var first=text(healthy);
        assertEquals(Set.of("vehicles","history"),strings(first.path("topics")));
        assertEquals(Set.of("truck-a"),strings(first.path("devices")));

        revisions.set(List.of(new Revision("alpha","history","truck-a",1),
            new Revision("alpha","history","truck-b",1),new Revision("alpha","vehicles","",1),
            new Revision("alpha","trips","",1)));
        refreshQuickly();
        assertEquals(Set.of("history","trips"),strings(text(healthy).path("topics")));
        assertEquals(1,slow.writes.get(),"Only one send may be in flight");
        assertNull(outsider.messages.poll(100,TimeUnit.MILLISECONDS),"No cross-tenant invalidation");

        slow.unblock();
        ready(slow);
        var recovered=text(slow);
        assertEquals(Set.of("history","vehicles","trips"),strings(recovered.path("topics")));
        assertEquals(Set.of("truck-a","truck-b"),strings(recovered.path("devices")));
        assertNull(slow.messages.poll(100,TimeUnit.MILLISECONDS),"Updates were coalesced, not replayed");
    }

    @Test void pendingHistoryScopeBroadensToNullRatherThanExceedingDeviceBudget() throws Exception {
        var slow=socket("slow-large",true,false,false); authenticate(slow,"alpha");
        refreshQuickly();
        assertTrue(slow.firstWriteStarted.await(2,TimeUnit.SECONDS));
        var all = new ArrayList<Revision>();
        for(int batch=0;batch<3;batch++) {
            for(int i=0;i<60;i++) all.add(new Revision("alpha","history","truck-"+(batch*60+i),1));
            revisions.set(List.copyOf(all));
            refreshQuickly();
        }
        assertEquals(1,slow.writes.get());
        slow.unblock(); ready(slow);
        var pending=text(slow);
        assertEquals(Set.of("history"),strings(pending.path("topics")));
        assertTrue(pending.path("devices").isNull(),"Unscoped history invalidation replaces an oversized union");
        assertNull(slow.messages.poll(100,TimeUnit.MILLISECONDS));
    }

    @Test void revocationDiscardsPendingFramesAndSlowCloseDoesNotBlockOthers() throws Exception {
        var slow=socket("revoked",true,true,false); var token=authenticate(slow,"alpha");
        var healthy=socket("active",false,false,false); authenticate(healthy,"alpha");
        refreshQuickly(); ready(healthy);
        assertTrue(slow.firstWriteStarted.await(2,TimeUnit.SECONDS));
        revisions.set(List.of(new Revision("alpha","vehicles","",1)));
        refreshQuickly(); text(healthy);
        revoked.add(token);
        refreshQuickly();
        slow.allowFirstWrite.countDown();
        assertTrue(slow.closeStarted.await(2,TimeUnit.SECONDS));
        revisions.set(List.of(new Revision("alpha","vehicles","",2)));
        refreshQuickly(); text(healthy);
        slow.allowClose.countDown(); close(slow,CloseStatus.POLICY_VIOLATION);
        ready(slow); // The already in-flight frame cannot be recalled.
        assertNull(slow.messages.poll(100,TimeUnit.MILLISECONDS),"No queued change may leave a revoked session");
    }

    @Test void transportFailureClosesOnlyTheAffectedSocketAndNewConnectionResyncs() throws Exception {
        var failing=socket("fail",false,false,true); authenticate(failing,"alpha");
        var healthy=socket("good",false,false,false); authenticate(healthy,"alpha");
        refreshQuickly(); ready(healthy); close(failing,CloseStatus.SERVER_ERROR);
        var replacement=socket("retry",false,false,false); authenticate(replacement,"alpha");
        refreshQuickly(); ready(replacement);
        assertEquals(1,failing.writes.get());
    }

    @Test void admissionBoundIncludesDisconnectedClientUntilItsWriterExits() throws Exception {
        var slow=socket("retiring",true,false,false); authenticate(slow,"alpha");
        refreshQuickly(); assertTrue(slow.firstWriteStarted.await(2,TimeUnit.SECONDS));
        for(int i=0;i<249;i++) socket("idle-"+i,false,false,false);
        slow.open.set(false);
        live.afterConnectionClosed(slow.session,CloseStatus.NORMAL);
        var rejected=socket("extra",false,false,false);
        close(rejected,CloseStatus.SERVICE_OVERLOAD);
        slow.unblock();
        // Wait for the worker to release its admission slot without relying
        // on timing of any other socket or scheduling a retry task.
        var slotsField=LiveUpdates.class.getDeclaredField("slots");
        slotsField.setAccessible(true);
        var slots=(Semaphore)slotsField.get(live);
        assertTrue(slots.tryAcquire(2,TimeUnit.SECONDS));
        slots.release();
        var next=socket("next",false,false,false);
        authenticate(next,"alpha"); refreshQuickly(); ready(next);
    }

    @Test void handshakeFailureAndDuplicateIdDoNotConsumeAnotherSlot() throws Exception {
        var broken=mock(WebSocketSession.class);
        when(broken.getId()).thenReturn("broken");
        doThrow(new IllegalStateException("fixture refused limit")).when(broken).setTextMessageSizeLimit(anyInt());
        assertThrows(IllegalStateException.class,()->live.afterConnectionEstablished(broken));
        var existing=socket("same-id",false,false,false);
        var duplicate=mock(WebSocketSession.class);
        when(duplicate.getId()).thenReturn("same-id");
        live.afterConnectionEstablished(duplicate);
        verify(duplicate).close(CloseStatus.SERVICE_OVERLOAD);
        live.afterConnectionClosed(duplicate,CloseStatus.SERVICE_OVERLOAD);
        var slotsField=LiveUpdates.class.getDeclaredField("slots");
        slotsField.setAccessible(true);
        var slots=(Semaphore)slotsField.get(live);
        assertEquals(249,slots.availablePermits());
        live.afterConnectionClosed(existing.session,CloseStatus.NORMAL);
        assertEquals(250,slots.availablePermits());
    }

    @Test void nativeTransportHasAnActualWriteAndCloseTimeout() throws Exception {
        var adapter=mock(WebSocketSession.class,withSettings().extraInterfaces(NativeWebSocketSession.class));
        when(adapter.getId()).thenReturn("native");
        var nativeSession=mock(jakarta.websocket.Session.class);
        var properties=new HashMap<String,Object>();
        when(nativeSession.getUserProperties()).thenReturn(properties);
        when(((NativeWebSocketSession)adapter).getNativeSession(jakarta.websocket.Session.class)).thenReturn(nativeSession);
        live.afterConnectionEstablished(adapter);
        assertEquals(2000L,properties.get("org.apache.tomcat.websocket.BLOCKING_SEND_TIMEOUT"));
        assertEquals(2000L,properties.get("org.apache.tomcat.websocket.SESSION_CLOSE_TIMEOUT"));
        assertEquals(100L,properties.get("org.apache.tomcat.websocket.ABNORMAL_SESSION_CLOSE_SEND_TIMEOUT"));
        live.afterConnectionClosed(adapter,CloseStatus.NORMAL);
    }
}
