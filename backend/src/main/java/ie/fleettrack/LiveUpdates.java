package ie.fleettrack;

import java.time.Instant;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.context.annotation.Configuration;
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
    private record Client(WebSocketSession session, Instant started, Jwt token) {}
    private final ConcurrentHashMap<String,Client> clients = new ConcurrentHashMap<>();
    private final JwtDecoder decoder;
    private final AccountAccess accounts;

    LiveUpdates(JwtDecoder decoder, AccountAccess accounts) { this.decoder = decoder; this.accounts = accounts; }

    @Override public void registerWebSocketHandlers(WebSocketHandlerRegistry registry) {
        registry.addHandler(this, "/ws");
    }

    @Override public void afterConnectionEstablished(WebSocketSession session) throws Exception {
        session.setTextMessageSizeLimit(4096);
        if (clients.size() >= 250) {
            session.close(CloseStatus.SERVICE_OVERLOAD);
            return;
        }
        clients.put(session.getId(), new Client(session, Instant.now(), null));
    }

    @Override protected void handleTextMessage(WebSocketSession session, TextMessage message) throws Exception {
        try {
            var token = decoder.decode(message.getPayload());
            if (!"ADMIN".equals(token.getClaimAsString("role")) || !accounts.current(token)) {
                session.close(CloseStatus.POLICY_VIOLATION);
                return;
            }
            clients.computeIfPresent(session.getId(), (id, client) -> new Client(session, client.started(), token));
        } catch (JwtException | IllegalArgumentException rejected) {
            session.close(CloseStatus.POLICY_VIOLATION);
        }
    }

    @Override public void afterConnectionClosed(WebSocketSession session, CloseStatus status) {
        clients.remove(session.getId());
    }

    @Scheduled(fixedDelay = 3500)
    void refresh() {
        Instant now = Instant.now();
        for (Client client : clients.values()) {
            try {
                if (client.token() == null) {
                    if (client.started().plusSeconds(10).isBefore(now)) client.session().close(CloseStatus.POLICY_VIOLATION);
                } else if (client.token().getExpiresAt() == null || client.token().getExpiresAt().isBefore(now)
                    || !accounts.current(client.token())) {
                    client.session().close(CloseStatus.POLICY_VIOLATION);
                } else if (client.session().isOpen()) {
                    client.session().sendMessage(new TextMessage("refresh"));
                }
            } catch (java.io.IOException | IllegalStateException unavailable) {
                clients.remove(client.session().getId());
            }
        }
    }
}
