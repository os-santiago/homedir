package io.homedir.notifications.global;

import com.scanales.homedir.util.AdminUtils;
import io.quarkus.security.identity.SecurityIdentity;
import io.quarkus.websockets.client.runtime.WebSocketPrincipal;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.json.Json;
import jakarta.json.JsonObject;
import jakarta.websocket.OnClose;
import jakarta.websocket.OnMessage;
import jakarta.websocket.OnOpen;
import jakarta.websocket.Session;
import jakarta.websocket.server.ServerEndpoint;
import java.io.StringReader;
import java.security.Principal;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Set;

/**
 * WebSocket endpoint broadcasting global notifications.
 *
 * <p>The identity of a session is taken exclusively from the security identity established during
 * the HTTP upgrade handshake. Client-sent fields (such as a {@code userId} in the hello message)
 * are never trusted. Anonymous sessions only receive notifications without an audience.
 */
@ServerEndpoint("/ws/global-notifications")
@ApplicationScoped
public class GlobalNotificationsWs {

  @Inject GlobalNotificationService service;
  @Inject com.scanales.homedir.service.UsageMetricsService metrics;

  @OnOpen
  public void onOpen(Session session) {
    service.register(session, resolveUserIds(session.getUserPrincipal()));
    metrics.recordWsHandshake(true);
  }

  @OnClose
  public void onClose(Session session) {
    service.unregister(session);
  }

  @OnMessage
  public void onMessage(String msg, Session session) {
    try {
      JsonObject json = Json.createReader(new StringReader(msg)).readObject();
      if ("hello".equals(json.getString("t", ""))) {
        long cursor = json.getJsonNumber("cursor").longValue();

        // ack
        session.getAsyncRemote().sendText("{" + "\"t\":\"hello-ack\"}");
        service.sendBacklog(session, cursor);
      }
    } catch (Exception e) {
      // ignore malformed messages
    }
  }

  /**
   * Resolves the user identifiers of the authenticated handshake principal. Returns an empty set
   * for anonymous connections.
   */
  static Set<String> resolveUserIds(Principal principal) {
    if (principal == null) {
      return Set.of();
    }
    Set<String> ids = new LinkedHashSet<>();
    if (principal instanceof WebSocketPrincipal wsPrincipal) {
      SecurityIdentity identity = wsPrincipal.getSecurityIdentity();
      if (identity == null || identity.isAnonymous()) {
        return Set.of();
      }
      addUserId(ids, identity.getPrincipal() != null ? identity.getPrincipal().getName() : null);
      addUserId(ids, AdminUtils.getClaim(identity, "email"));
      addUserId(ids, AdminUtils.getClaim(identity, "sub"));
    } else {
      addUserId(ids, principal.getName());
    }
    return ids.isEmpty() ? Set.of() : Set.copyOf(ids);
  }

  private static void addUserId(Set<String> target, String raw) {
    if (raw == null) {
      return;
    }
    String value = raw.trim().toLowerCase(Locale.ROOT);
    if (!value.isBlank()) {
      target.add(value);
    }
  }
}
