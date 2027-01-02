package ie.fleettrack;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PreDestroy;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletRequestWrapper;
import java.net.InetSocketAddress;
import java.io.IOException;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.http.server.ServerHttpRequest;
import org.springframework.http.server.ServerHttpResponse;
import org.springframework.http.server.ServletServerHttpRequest;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtException;
import org.springframework.web.socket.*;
import org.springframework.web.socket.adapter.NativeWebSocketSession;
import org.springframework.web.socket.config.annotation.*;
import org.springframework.web.socket.handler.TextWebSocketHandler;
import org.springframework.web.socket.server.HandshakeInterceptor;

@Configuration
@EnableWebSocket
class LiveUpdates extends TextWebSocketHandler implements WebSocketConfigurer {
    private static final TextMessage READY = new TextMessage("{\"type\":\"ready\"}");
    private static final int MAX_CLIENTS = 250;
    private static final int MAX_PENDING = 32;
    private static final int MAX_PENDING_PER_PEER = 8;
    private static final int MAX_AUTH_CHECKS = 4;
    private static final int MAX_RATE_PEERS = 1024;
    private static final int MAX_UPGRADES_PER_PEER = 30;
    private static final int MAX_UPGRADES_GLOBAL = 120;
    private static final long RATE_WINDOW_NS = TimeUnit.SECONDS.toNanos(10);
    private static final long AUTH_TIMEOUT_MS = 4_000;
    private static final String PEER = LiveUpdates.class.getName()+".peer";
    private static final int MAX_HISTORY_DEVICES = 100;
    private static final int MAX_DEVICE_ID_LENGTH = 256;
    private static final long SEND_TIMEOUT_MS = 2_000;

    // Change messages invalidate REST snapshots, not ordered business events. A
    // pending change can therefore union its scope without losing information.
    private static final class Change {
        private final SortedSet<String> topics;
        private final SortedSet<String> devices;
        private TextMessage encoded;

        Change(SortedSet<String> topics, SortedSet<String> devices) {
            this.topics=Collections.unmodifiableSortedSet(new TreeSet<>(topics));
            this.devices=devices==null || devices.size()>MAX_HISTORY_DEVICES
                || devices.stream().anyMatch(id->id.isEmpty() || id.length()>MAX_DEVICE_ID_LENGTH)
                ? null : Collections.unmodifiableSortedSet(new TreeSet<>(devices));
        }
        Change merge(Change other) {
            var mergedTopics=new TreeSet<>(topics);
            mergedTopics.addAll(other.topics);
            if (devices==null || other.devices==null) return new Change(mergedTopics,null);
            var mergedDevices=new TreeSet<>(devices);
            mergedDevices.addAll(other.devices);
            return new Change(mergedTopics,mergedDevices);
        }

        // Reuse the serialized message for healthy clients in the same group.
        // A coalesced scope belongs to one mailbox and is encoded on demand.
        synchronized TextMessage message(ObjectMapper json) throws IOException {
            if (encoded==null) {
                var data=new LinkedHashMap<String,Object>();
                data.put("type","change");
                data.put("topics",topics);
                data.put("devices",devices);
                encoded=new TextMessage(json.writeValueAsString(data));
            }
            return encoded;
        }
    }

    // One writer at a time per client. The monitor protects only memory,
    // never authentication/DB queries, serialization, or socket I/O.
    private static final class Client {
        final WebSocketSession session;
        final String peer;
        final long startedNs=System.nanoTime();
        ScheduledFuture<?> deadline;
        boolean authenticating, authenticatedSlot;
        Jwt token;
        boolean readyQueued, pendingReady, pendingPing, writing, terminal, retired;
        Change pendingChange;
        CloseStatus closeRequested;
        Client(WebSocketSession session,String peer) { this.session=session; this.peer=peer; }
    }
    private record Snapshot(Client client, Jwt token) {}
    private record ChangeKey(String topic,String subject) {}

    private final ConcurrentHashMap<String,Client> clients = new ConcurrentHashMap<>();
    // Pending sockets never borrow capacity reserved for authenticated admins.
    private final Semaphore slots = new Semaphore(MAX_CLIENTS);
    private final Semaphore pendingSlots = new Semaphore(MAX_PENDING);
    private final Semaphore authChecks = new Semaphore(MAX_AUTH_CHECKS);
    private final Map<String,Integer> pendingByPeer = new HashMap<>();
    private record RateWindow(long start,int count) {}
    private final Map<String,RateWindow> upgradesByPeer = new HashMap<>();
    private RateWindow globalUpgrades = new RateWindow(0,0);
    private final ScheduledThreadPoolExecutor deadlines = new ScheduledThreadPoolExecutor(1,
        Thread.ofPlatform().daemon().name("fleet-ws-deadline").factory());
    private final Object admission = new Object();
    private boolean stopping;

    // A task exists only while a mailbox has work. Admission retains its
    // slot until the writer exits, even after a peer disconnects. Thus slow
    // or closing sessions cannot create an unbounded pool of writer tasks.
    private final ExecutorService writers = Executors.newThreadPerTaskExecutor(
        Thread.ofVirtual().name("fleet-ws-writer-",0).factory());
    // Only the scheduled reader touches this map. New sessions get a resync.
    private Map<String,Map<ChangeKey,Long>> previous = Map.of();
    private Instant nextPing = Instant.EPOCH;
    private final JwtDecoder decoder;
    private final AccountAccess accounts;
    private final NamedParameterJdbcTemplate db;
    private final ObjectMapper json;

    LiveUpdates(JwtDecoder decoder, AccountAccess accounts, NamedParameterJdbcTemplate db, ObjectMapper json) {
        this.decoder=decoder; this.accounts=accounts; this.db=db; this.json=json;
        deadlines.setRemoveOnCancelPolicy(true);
    }

    @Override public void registerWebSocketHandlers(WebSocketHandlerRegistry registry) {
        registry.addHandler(this, "/ws").addInterceptors(new HandshakeInterceptor() {
            @Override public boolean beforeHandshake(ServerHttpRequest request,ServerHttpResponse response,
                    WebSocketHandler handler,Map<String,Object> attributes) {
                String peer=transportPeer(request);
                if (!allowUpgrade(peer,System.nanoTime())) {
                    response.setStatusCode(HttpStatus.TOO_MANY_REQUESTS);
                    return false;
                }
                attributes.put(PEER,peer);
                return true;
            }
            @Override public void afterHandshake(ServerHttpRequest request,ServerHttpResponse response,
                    WebSocketHandler handler,Exception failure) {}
        });
    }

    // Use the physical peer rather than caller-controlled Forwarded headers.
    // Behind a reverse proxy the limit is shared by that proxy's connections.
    private static String transportPeer(ServerHttpRequest request) {
        if (request instanceof ServletServerHttpRequest servlet) {
            ServletRequest raw=servlet.getServletRequest();
            while (raw instanceof ServletRequestWrapper wrapper) raw=wrapper.getRequest();
            return raw.getRemoteAddr();
        }
        return peerAddress(request.getRemoteAddress());
    }

    private static String peerAddress(InetSocketAddress address) {
        return address==null ? "unknown" : address.getAddress()==null
            ? address.getHostString() : address.getAddress().getHostAddress();
    }

    // Fixed windows and a bounded peer table limit unauthenticated upgrade
    // attempts (including failed handshakes) before allocating a WebSocket.
    boolean allowUpgrade(String peer,long now) {
        synchronized (admission) {
            if (stopping || pendingSlots.availablePermits()==0
                || pendingByPeer.getOrDefault(peer,0)>=MAX_PENDING_PER_PEER) return false;
            if (now-globalUpgrades.start()>=RATE_WINDOW_NS || globalUpgrades.count()==0)
                globalUpgrades=new RateWindow(now,0);
            if (globalUpgrades.count()>=MAX_UPGRADES_GLOBAL) return false;
            var peerWindow=upgradesByPeer.get(peer);
            if (peerWindow==null || now-peerWindow.start()>=RATE_WINDOW_NS) {
                if (peerWindow==null && upgradesByPeer.size()>=MAX_RATE_PEERS) {
                    upgradesByPeer.values().removeIf(window->now-window.start()>=RATE_WINDOW_NS);
                    if (upgradesByPeer.size()>=MAX_RATE_PEERS) return false;
                }
                peerWindow=new RateWindow(now,0);
            }
            if (peerWindow.count()>=MAX_UPGRADES_PER_PEER) return false;
            upgradesByPeer.put(peer,new RateWindow(peerWindow.start(),peerWindow.count()+1));
            globalUpgrades=new RateWindow(globalUpgrades.start(),globalUpgrades.count()+1);
            return true;
        }
    }

    @Override public void afterConnectionEstablished(WebSocketSession session) throws Exception {
        session.setTextMessageSizeLimit(4096);
        configureTransportTimeouts(session);
        String peer=session.getAttributes().get(PEER) instanceof String trusted ? trusted : peerAddress(session.getRemoteAddress());
        synchronized (admission) {
            if (!stopping && pendingByPeer.getOrDefault(peer,0)<MAX_PENDING_PER_PEER
                && pendingSlots.tryAcquire()) {
                var client=new Client(session,peer);
                if (clients.putIfAbsent(session.getId(),client)==null) {
                    pendingByPeer.merge(peer,1,Integer::sum);
                    // The authentication deadline is independent of the DB
                    // refresh cycle and cannot be extended by partial frames.
                    client.deadline=deadlines.schedule(()->expirePending(client),AUTH_TIMEOUT_MS,TimeUnit.MILLISECONDS);
                    return;
                }
                pendingSlots.release();
            }
        }
        // Rejected upgrades never enter the scheduled reader or writer pool.
        session.close(CloseStatus.SERVICE_OVERLOAD);
    }

    private void expirePending(Client client) {
        synchronized (client) {
            if (!client.terminal && client.token==null) fail(client,CloseStatus.POLICY_VIOLATION);
        }
    }

    // Called under admission: promotion and retirement release precisely the
    // same peer reservation. Cancelled timers do not accumulate in the queue.
    private void releasePending(Client client) {
        pendingSlots.release();
        pendingByPeer.compute(client.peer,(peer,count)->count==null || count==1 ? null : count-1);
        if (client.deadline!=null) client.deadline.cancel(false);
    }

    // Spring Boot runs embedded Tomcat. Configure its actual blocking write
    // deadline (including ping), not merely Spring's message buffer timeout.
    // Also shorten the close handshake so a non-reading peer is retired.
    private void configureTransportTimeouts(WebSocketSession session) {
        if (session instanceof NativeWebSocketSession adapter) {
            var nativeSession=adapter.getNativeSession(jakarta.websocket.Session.class);
            if (nativeSession!=null) {
                var properties=nativeSession.getUserProperties();
                properties.put("org.apache.tomcat.websocket.BLOCKING_SEND_TIMEOUT",SEND_TIMEOUT_MS);
                properties.put("org.apache.tomcat.websocket.SESSION_CLOSE_TIMEOUT",SEND_TIMEOUT_MS);
                properties.put("org.apache.tomcat.websocket.ABNORMAL_SESSION_CLOSE_SEND_TIMEOUT",100L);
            }
        }
    }

    @Override protected void handleTextMessage(WebSocketSession session, TextMessage message) {
        var client = clients.get(session.getId());
        if (client == null || client.session!=session) return;
        synchronized (client) {
            if (client.terminal || client.token!=null || client.authenticating) return;
            // Each connection gets one authentication attempt. Keep the
            // expensive JWT/account checks independently bounded so pending
            // sockets cannot occupy every database connection.
            if (!authChecks.tryAcquire()) {
                fail(client,CloseStatus.SERVICE_OVERLOAD);
                return;
            }
            client.authenticating=true;
        }
        try {
            var token = decoder.decode(message.getPayload());
            if (!eligible(token,Instant.now()) || !"ADMIN".equals(token.getClaimAsString("role")) || !accounts.current(token)) {
                fail(client,CloseStatus.POLICY_VIOLATION);
                return;
            }
            synchronized (client) {
                if (client.terminal) return;
                if (System.nanoTime()-client.startedNs>=TimeUnit.MILLISECONDS.toNanos(AUTH_TIMEOUT_MS)) {
                    fail(client,CloseStatus.POLICY_VIOLATION);
                    return;
                }
                synchronized (admission) {
                    if (!stopping && slots.tryAcquire()) {
                        client.authenticatedSlot=true;
                        releasePending(client);
                        client.token=token;
                        return;
                    }
                }
                fail(client,CloseStatus.SERVICE_OVERLOAD);
            }
        } catch (JwtException | IllegalArgumentException rejected) {
            fail(client,CloseStatus.POLICY_VIOLATION);
        } catch (RuntimeException unavailable) {
            fail(client,CloseStatus.SERVER_ERROR);
        } finally {
            authChecks.release();
            synchronized (client) {
                client.authenticating=false;
                if (client.terminal && !client.writing) retire(client);
            }
        }
    }

    @Override public void afterConnectionClosed(WebSocketSession session, CloseStatus status) {
        var client=clients.get(session.getId());
        if (client==null || client.session!=session) return;
        synchronized (client) {
            markTerminal(client,null);
            // The peer is gone. Keep its slot until an in-flight writer exits.
            client.closeRequested=null;
            if (!client.writing) retire(client);
        }
    }

    @Override public void handleTransportError(WebSocketSession session, Throwable error) {
        var client=clients.get(session.getId());
        if (client!=null && client.session==session) fail(client,CloseStatus.SERVER_ERROR);
    }

    private boolean eligible(Jwt token,Instant now) {
        return token!=null && token.getExpiresAt()!=null && token.getExpiresAt().isAfter(now);
    }

    @Scheduled(fixedDelay = 3500)
    void refresh() {
        var snapshot=new ArrayList<Snapshot>();
        for (Client client : clients.values()) synchronized (client) {
            if (!client.terminal && client.token!=null) snapshot.add(new Snapshot(client,client.token));
        }
        try {
            refresh(snapshot);
        } catch (RuntimeException failure) {
            // Let the browser use its fallback while the revision store is unavailable.
            // Close requests, like writes, never perform socket I/O on this thread.
            snapshot.forEach(client -> close(client,CloseStatus.SERVER_ERROR));
            throw failure;
        }
    }

    private void refresh(List<Snapshot> snapshot) {
        var now = Instant.now();
        var valid = accounts.current(snapshot.stream().filter(c->eligible(c.token(),now)).map(Snapshot::token).distinct().toList());
        var groups = new HashMap<String,List<Snapshot>>();
        for (Snapshot view : snapshot) {
            if (!valid.contains(view.token())) close(view,CloseStatus.POLICY_VIOLATION);
            else groups.computeIfAbsent(view.token().getClaimAsString("org"),k->new ArrayList<>()).add(view);
        }

        var current = new HashMap<String,Map<ChangeKey,Long>>();
        if (!groups.isEmpty()) db.query("""
            SELECT organization_id,topic,subject,revision FROM fleet_change_revisions WHERE organization_id IN (:orgs)
            """,Map.of("orgs",groups.keySet()),rs->{
                current.computeIfAbsent(rs.getString(1),k->new HashMap<>())
                    .put(new ChangeKey(rs.getString(2),rs.getString(3)),rs.getLong(4));
            });

        boolean ping = !now.isBefore(nextPing);
        if (ping) nextPing=now.plusSeconds(20);
        for (var entry : groups.entrySet()) {
            String org = entry.getKey();
            var before = previous.getOrDefault(org,Map.of());
            var after = current.getOrDefault(org,Map.of());
            var topics = new TreeSet<String>();
            var devices = new TreeSet<String>();
            for (var revision : after.entrySet()) {
                var key = revision.getKey();
                if (revision.getValue().equals(before.get(key))) continue;
                topics.add(key.topic());
                if (key.topic().equals("history")) devices.add(key.subject());
            }
            Change change = topics.isEmpty() ? null : new Change(topics,devices);
            // Each organization has an independent immutable change scope.
            for (Snapshot view : entry.getValue()) publish(view,change,ping);
        }
        previous=current;
    }

    private void publish(Snapshot view,Change change,boolean ping) {
        Client client=view.client;
        synchronized (client) {
            if (client.terminal || client.token!=view.token) return;
            if (!client.readyQueued) {
                // Initial ready causes a full REST resync. Future changes can
                // queue behind it even if the ready write is stalled.
                client.readyQueued=true;
                client.pendingReady=true;
            } else if (change!=null) {
                client.pendingChange=client.pendingChange==null ? change : client.pendingChange.merge(change);
                client.pendingPing=false;
            } else if (ping && client.pendingChange==null && !client.pendingReady) client.pendingPing=true;
            if (client.pendingReady || client.pendingChange!=null || client.pendingPing) startWriter(client);
        }
    }

    private void startWriter(Client client) {
        // Called with the client monitor held. Never submit twice for a client.
        if (client.writing) return;
        client.writing=true;
        writers.execute(()->drain(client));
    }

    private void drain(Client client) {
        for (;;) {
            CloseStatus closeStatus;
            Change change=null;
            boolean ready=false;
            synchronized (client) {
                if (!client.terminal && !eligible(client.token,Instant.now()))
                    markTerminal(client,CloseStatus.POLICY_VIOLATION);
                closeStatus=client.closeRequested;
                if (client.terminal) {
                    if (closeStatus==null) { retire(client); return; }
                } else if (client.pendingReady) {
                    client.pendingReady=false;
                    ready=true;
                } else if (client.pendingChange!=null) {
                    change=client.pendingChange;
                    client.pendingChange=null;
                    // Any new invalidation also serves as socket activity.
                    client.pendingPing=false;
                } else if (client.pendingPing) client.pendingPing=false;
                else {
                    client.writing=false;
                    return;
                }
            }

            if (closeStatus!=null) {
                try { if (client.session.isOpen()) client.session.close(closeStatus); }
                catch (IOException | RuntimeException ignored) {}
                finally { synchronized (client) { retire(client); } }
                return;
            }

            try {
                WebSocketMessage<?> message;
                if (ready) message=READY;
                else if (change!=null) message=change.message(json);
                else message=new PingMessage();

                // Recheck after serialization: a previous refresh may have
                // revoked this token. Only an already-in-flight frame cannot
                // be recalled; all pending frames are discarded at revocation.
                synchronized (client) {
                    if (client.terminal) continue;
                    if (!eligible(client.token,Instant.now())) {
                        markTerminal(client,CloseStatus.POLICY_VIOLATION);
                        continue;
                    }
                }
                if (!client.session.isOpen()) {
                    synchronized (client) { markTerminal(client,null); }
                    continue;
                }
                client.session.sendMessage(message);
            } catch (IOException | RuntimeException unavailable) {
                fail(client,CloseStatus.SERVER_ERROR);
            }
        }
    }

    private void close(Snapshot view,CloseStatus status) {
        // Do not close a session that authenticated since the snapshot.
        Client client=view.client;
        synchronized (client) {
            if (!client.terminal && client.token==view.token) {
                markTerminal(client,status);
                startWriter(client);
            }
        }
    }

    private void fail(Client client,CloseStatus status) {
        synchronized (client) {
            if (!client.terminal) {
                markTerminal(client,status);
                startWriter(client);
            }
        }
    }

    private void markTerminal(Client client,CloseStatus status) {
        client.terminal=true;
        client.closeRequested=status;
        client.pendingReady=false;
        client.pendingPing=false;
        client.pendingChange=null;
    }

    private void retire(Client client) {
        if (client.retired) return;
        client.writing=false;
        // A closed socket whose auth check still runs keeps its pending slot
        // until that check returns, bounding in-flight work during timeouts.
        if (client.authenticating) return;
        client.retired=true;
        clients.remove(client.session.getId(),client);
        synchronized (admission) {
            if (client.authenticatedSlot) slots.release();
            else releasePending(client);
        }
    }

    @PreDestroy void shutdown() {
        synchronized (admission) { stopping=true; }
        deadlines.shutdownNow();
        clients.values().forEach(client->fail(client,CloseStatus.GOING_AWAY));
        writers.shutdown();
        try {
            if (!writers.awaitTermination(5,TimeUnit.SECONDS)) writers.shutdownNow();
        } catch (InterruptedException interrupted) {
            writers.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }
}
