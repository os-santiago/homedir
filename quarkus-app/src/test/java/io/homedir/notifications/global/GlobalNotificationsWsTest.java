package io.homedir.notifications.global;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.quarkus.test.InjectMock;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.security.TestSecurity;
import jakarta.inject.Inject;
import jakarta.json.Json;
import jakarta.json.JsonObject;
import jakarta.websocket.ClientEndpointConfig;
import jakarta.websocket.ContainerProvider;
import jakarta.websocket.Endpoint;
import jakarta.websocket.EndpointConfig;
import jakarta.websocket.Session;
import jakarta.websocket.WebSocketContainer;
import java.io.StringReader;
import java.net.URI;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

@QuarkusTest
public class GlobalNotificationsWsTest {
  @TestHTTPResource("ws/global-notifications")
  URI httpUri;

  private static final String VICTIM = "victim@example.com";
  private static final String HELLO = "{\"t\":\"hello\",\"cursor\":0}";

  @Inject GlobalNotificationService service;
  @InjectMock NotificationAudienceResolver audienceResolver;

  private WsClient connect() throws Exception {
    return connect(HELLO);
  }

  private WsClient connect(String hello) throws Exception {
    URI wsUri = URI.create("ws://" + httpUri.getAuthority() + "/ws/global-notifications");
    WebSocketContainer c = ContainerProvider.getWebSocketContainer();
    WsClient client = new WsClient(hello);
    c.connectToServer(client, ClientEndpointConfig.Builder.create().build(), wsUri);
    return client;
  }

  @BeforeEach
  public void clear() {
    for (GlobalNotification g : service.latest(1000)) {
      service.removeById(g.id);
    }
  }

  static class WsClient extends Endpoint {
    final BlockingQueue<String> messages = new LinkedBlockingQueue<>();
    final String hello;

    WsClient(String hello) {
      this.hello = hello;
    }

    @Override
    public void onOpen(Session session, EndpointConfig config) {
      session.addMessageHandler(String.class, messages::add);
      session.getAsyncRemote().sendText(hello);
    }
  }

  private static GlobalNotification notification(String id, String audience) {
    GlobalNotification n = new GlobalNotification();
    n.id = id;
    n.type = "TEST";
    n.title = id;
    n.message = id;
    n.dedupeKey = id + "-" + System.nanoTime();
    n.createdAt = System.currentTimeMillis();
    if (audience != null) {
      n.audience = audience;
      n.eventId = "ev-1524";
    }
    return n;
  }

  private static JsonObject parse(String raw) {
    assertNotNull(raw);
    return Json.createReader(new StringReader(raw)).readObject();
  }

  private void targetAudienceAtVictim() {
    Mockito.when(audienceResolver.resolveAudience("staff", "ev-1524")).thenReturn(Set.of(VICTIM));
  }

  @Test
  public void spoofedUserIdIsIgnoredForBacklogAndBroadcast() throws Exception {
    targetAudienceAtVictim();
    assertTrue(service.enqueue(notification("public-backlog", null)));
    assertTrue(service.enqueue(notification("targeted-backlog", "staff")));

    WsClient c = connect("{\"t\":\"hello\",\"cursor\":0,\"userId\":\"" + VICTIM + "\"}");
    assertEquals("hello-ack", parse(c.messages.poll(5, TimeUnit.SECONDS)).getString("t"));
    assertEquals("public-backlog", parse(c.messages.poll(5, TimeUnit.SECONDS)).getString("id"));
    assertNull(c.messages.poll(1, TimeUnit.SECONDS));

    assertTrue(service.enqueue(notification("targeted-live", "staff")));
    assertNull(c.messages.poll(1, TimeUnit.SECONDS));
    assertTrue(service.enqueue(notification("public-live", null)));
    assertEquals("public-live", parse(c.messages.poll(5, TimeUnit.SECONDS)).getString("id"));
  }

  @Test
  @TestSecurity(user = "someone-else@example.com")
  public void authenticatedUserOutsideAudienceCannotClaimVictimIdentity() throws Exception {
    targetAudienceAtVictim();
    assertTrue(service.enqueue(notification("targeted-backlog", "staff")));

    WsClient c = connect("{\"t\":\"hello\",\"cursor\":0,\"userId\":\"" + VICTIM + "\"}");
    assertEquals("hello-ack", parse(c.messages.poll(5, TimeUnit.SECONDS)).getString("t"));
    assertNull(c.messages.poll(1, TimeUnit.SECONDS));

    assertTrue(service.enqueue(notification("targeted-live", "staff")));
    assertNull(c.messages.poll(1, TimeUnit.SECONDS));
  }

  @Test
  @TestSecurity(user = "Victim@Example.com")
  public void authenticatedAudienceMemberReceivesTargetedBacklogAndBroadcast() throws Exception {
    targetAudienceAtVictim();
    assertTrue(service.enqueue(notification("targeted-backlog", "staff")));

    WsClient c = connect();
    assertEquals("hello-ack", parse(c.messages.poll(5, TimeUnit.SECONDS)).getString("t"));
    assertEquals("targeted-backlog", parse(c.messages.poll(5, TimeUnit.SECONDS)).getString("id"));

    assertTrue(service.enqueue(notification("targeted-live", "staff")));
    assertEquals("targeted-live", parse(c.messages.poll(5, TimeUnit.SECONDS)).getString("id"));
  }

  @Test
  public void broadcastIsReceivedByAllClients() throws Exception {
    WsClient c1 = connect();
    WsClient c2 = connect();
    // drain hello-ack
    c1.messages.poll(5, TimeUnit.SECONDS);
    c2.messages.poll(5, TimeUnit.SECONDS);
    GlobalNotification n = new GlobalNotification();
    n.id = "1";
    n.type = "TEST";
    n.title = "t";
    n.message = "m";
    n.dedupeKey = "k1";
    service.enqueue(n);
    String m1 = c1.messages.poll(5, TimeUnit.SECONDS);
    String m2 = c2.messages.poll(5, TimeUnit.SECONDS);
    assertNotNull(m1);
    assertNotNull(m2);
    JsonObject j1 = Json.createReader(new StringReader(m1)).readObject();
    JsonObject j2 = Json.createReader(new StringReader(m2)).readObject();
    assertEquals("notif", j1.getString("t"));
    assertEquals("notif", j2.getString("t"));
  }

  @Test
  public void backlogSkipsOldNotifications() throws Exception {
    long startOfDay =
        LocalDate.now(ZoneId.systemDefault())
            .atStartOfDay(ZoneId.systemDefault())
            .toInstant()
            .toEpochMilli();
    GlobalNotification old = new GlobalNotification();
    old.id = "old";
    old.type = "TEST";
    old.title = "o";
    old.message = "o";
    old.dedupeKey = "old";
    old.createdAt = startOfDay - 1000;
    assertTrue(service.enqueue(old));
    GlobalNotification today = new GlobalNotification();
    today.id = "new";
    today.type = "TEST";
    today.title = "n";
    today.message = "n";
    today.dedupeKey = "new";
    today.createdAt = startOfDay + 1000;
    assertTrue(service.enqueue(today));
    WsClient c = connect();
    String m1 = c.messages.poll(5, TimeUnit.SECONDS);
    assertNotNull(m1);
    JsonObject ack = Json.createReader(new StringReader(m1)).readObject();
    assertEquals("hello-ack", ack.getString("t"));
    String m2 = c.messages.poll(5, TimeUnit.SECONDS);
    assertNotNull(m2);
    JsonObject j = Json.createReader(new StringReader(m2)).readObject();
    assertEquals("notif", j.getString("t"));
    assertEquals("new", j.getString("id"));
    assertNull(c.messages.poll(1, TimeUnit.SECONDS));
  }

  @Disabled
  @Test
  public void backlogIsSentOnReconnect() throws Exception {
    GlobalNotification n = new GlobalNotification();
    n.id = "2";
    n.type = "TEST";
    n.title = "b";
    n.message = "b";
    n.dedupeKey = "k" + System.nanoTime();
    assertTrue(service.enqueue(n));
    WsClient c = connect();
    // first message should be hello-ack or backlog; just ensure we receive something
    assertNotNull(c.messages.poll(5, TimeUnit.SECONDS));
  }
}
