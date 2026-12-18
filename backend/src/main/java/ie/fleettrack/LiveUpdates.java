package ie.fleettrack;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtException;
import org.springframework.web.socket.*;
import org.springframework.web.socket.config.annotation.*;
import org.springframework.web.socket.handler.TextWebSocketHandler;

@Configuration
@EnableWebSocket
class LiveUpdates extends TextWebSocketHandler implements WebSocketConfigurer {
    private static final TextMessage READY = new TextMessage("{\"type\":\"ready\"}");
    private static final int MAX_HISTORY_DEVICES = 100;
    private record Client(WebSocketSession session, Instant started, Jwt token, boolean ready) {}
    private record ChangeKey(String topic,String subject) {}
    private final ConcurrentHashMap<String,Client> clients = new ConcurrentHashMap<>();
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
        if (clients.size() >= 250) {
            session.close(CloseStatus.SERVICE_OVERLOAD);
            return;
        }
        clients.put(session.getId(),new Client(session,Instant.now(),null,false));
    }

    @Override protected void handleTextMessage(WebSocketSession session, TextMessage message) throws Exception {
        var client = clients.get(session.getId());
        if (client == null || client.token() != null) return;
        try {
            var token = decoder.decode(message.getPayload());
            if (!"ADMIN".equals(token.getClaimAsString("role")) || !accounts.current(token)) {
                session.close(CloseStatus.POLICY_VIOLATION);
                return;
            }
            clients.replace(session.getId(),client,new Client(session,client.started(),token,false));
        } catch (JwtException | IllegalArgumentException rejected) {
            session.close(CloseStatus.POLICY_VIOLATION);
        }
    }

    @Override public void afterConnectionClosed(WebSocketSession session, CloseStatus status) {
        clients.remove(session.getId());
    }

    private boolean eligible(Client client,Instant now) {
        return client.token()!=null && client.token().getExpiresAt()!=null && client.token().getExpiresAt().isAfter(now);
    }

    @Scheduled(fixedDelay = 3500)
    void refresh() throws com.fasterxml.jackson.core.JsonProcessingException {
        var snapshot = List.copyOf(clients.values());
        try {
            refresh(snapshot);
        } catch (RuntimeException | com.fasterxml.jackson.core.JsonProcessingException failure) {
            // Let the browser use its fallback while the revision store is unavailable.
            snapshot.forEach(client -> close(client,CloseStatus.SERVER_ERROR));
            throw failure;
        }
    }

    private void refresh(List<Client> snapshot) throws com.fasterxml.jackson.core.JsonProcessingException {
        var now = Instant.now();
        var valid = accounts.current(snapshot.stream().filter(c->eligible(c,now)).map(Client::token).distinct().toList());
        var groups = new HashMap<String,List<Client>>();
        for (Client client : snapshot) {
            if (client.token()==null) {
                if (client.started().plusSeconds(10).isBefore(now)) close(client,CloseStatus.POLICY_VIOLATION);
            } else if (!valid.contains(client.token())) close(client,CloseStatus.POLICY_VIOLATION);
            else groups.computeIfAbsent(client.token().getClaimAsString("org"),k->new ArrayList<>()).add(client);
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
            TextMessage change = null;
            if (!topics.isEmpty()) {
                var changeData = new LinkedHashMap<String,Object>();
                changeData.put("type","change");
                changeData.put("topics",topics);
                changeData.put("devices",devices.contains("") || devices.size()>MAX_HISTORY_DEVICES ? null : devices);
                change = new TextMessage(json.writeValueAsString(changeData));
            }
            for (Client client : entry.getValue()) {
                if (!client.ready()) {
                    if (send(client,READY)) clients.replace(client.session().getId(),client,
                        new Client(client.session(),client.started(),client.token(),true));
                } else if (change != null) send(client,change);
                else if (ping) send(client,new PingMessage());
            }
        }
        previous=current;
    }

    private boolean send(Client client, WebSocketMessage<?> message) {
        try {
            if (client.session().isOpen()) {
                client.session().sendMessage(message);
                return true;
            }
        } catch (java.io.IOException | IllegalStateException unavailable) {
            try { client.session().close(CloseStatus.SERVER_ERROR); }
            catch (java.io.IOException | IllegalStateException ignored) {}
        }
        clients.remove(client.session().getId(),client);
        return false;
    }

    private void close(Client client,CloseStatus status) {
        // Do not close a session that authenticated since the snapshot.
        if (!clients.remove(client.session().getId(),client)) return;
        try { client.session().close(status); }
        catch (java.io.IOException | IllegalStateException ignored) {}
    }
}
