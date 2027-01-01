package ie.fleettrack;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtException;
import org.springframework.web.socket.*;
import org.springframework.web.socket.adapter.NativeWebSocketSession;
import org.springframework.web.socket.config.annotation.*;
import org.springframework.web.socket.handler.TextWebSocketHandler;

@Configuration
@EnableWebSocket
class LiveUpdates extends TextWebSocketHandler implements WebSocketConfigurer {
    private static final TextMessage READY = new TextMessage("{\"type\":\"ready\"}");
    private static final int MAX_CLIENTS = 250;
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
        final Instant started=Instant.now();
        Jwt token;
        boolean readyQueued, pendingReady, pendingPing, writing, terminal, retired;
        Change pendingChange;
        CloseStatus closeRequested;
        Client(WebSocketSession session) { this.session=session; }
    }
    private record Snapshot(Client client, Jwt token) {}
    private record ChangeKey(String topic,String subject) {}

    private final ConcurrentHashMap<String,Client> clients = new ConcurrentHashMap<>();
    private final Semaphore slots = new Semaphore(MAX_CLIENTS);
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
    }

    @Override public void registerWebSocketHandlers(WebSocketHandlerRegistry registry) {
        registry.addHandler(this, "/ws");
    }

    @Override public void afterConnectionEstablished(WebSocketSession session) throws Exception {
        session.setTextMessageSizeLimit(4096);
        configureTransportTimeouts(session);
        synchronized (admission) {
            if (!stopping && slots.tryAcquire()) {
                if (clients.putIfAbsent(session.getId(),new Client(session))==null) return;
                slots.release();
            }
        }
        // Rejected upgrades never enter the scheduled reader or writer pool.
        session.close(CloseStatus.SERVICE_OVERLOAD);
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
            if (client.terminal || client.token!=null) return;
        }
        try {
            var token = decoder.decode(message.getPayload());
            if (!"ADMIN".equals(token.getClaimAsString("role")) || !accounts.current(token)) {
                close(new Snapshot(client,null),CloseStatus.POLICY_VIOLATION);
                return;
            }
            synchronized (client) {
                if (!client.terminal && client.token==null) client.token=token;
            }
        } catch (JwtException | IllegalArgumentException rejected) {
            close(new Snapshot(client,null),CloseStatus.POLICY_VIOLATION);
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
            if (!client.terminal) snapshot.add(new Snapshot(client,client.token));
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
            if (view.token()==null) {
                if (view.client.started.plusSeconds(10).isBefore(now)) close(view,CloseStatus.POLICY_VIOLATION);
            } else if (!valid.contains(view.token())) close(view,CloseStatus.POLICY_VIOLATION);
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
        client.retired=true;
        client.writing=false;
        clients.remove(client.session.getId(),client);
        slots.release();
    }

    @PreDestroy void shutdown() {
        synchronized (admission) { stopping=true; }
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
