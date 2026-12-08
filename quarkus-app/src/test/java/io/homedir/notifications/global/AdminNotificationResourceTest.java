package io.homedir.notifications.global;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.*;

import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.security.TestSecurity;
import io.restassured.http.ContentType;
import jakarta.inject.Inject;
import jakarta.json.Json;
import jakarta.json.JsonArray;
import jakarta.json.JsonObject;
import jakarta.websocket.*;
import java.io.StringReader;
import java.net.URI;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

@QuarkusTest
public class AdminNotificationResourceTest {

  @TestHTTPResource("ws/global-notifications")
  URI httpUri;

  @Inject GlobalNotificationService service;

  @BeforeEach
  public void clear() {
    service.clearAll();
  }

  private WsClient connect() throws Exception {
    URI wsUri = URI.create("ws://" + httpUri.getAuthority() + "/ws/global-notifications");
    WebSocketContainer c = ContainerProvider.getWebSocketContainer();
    WsClient client = new WsClient();
    c.connectToServer(client, ClientEndpointConfig.Builder.create().build(), wsUri);
    return client;
  }

  private void drain(WsClient c) throws InterruptedException {
    while (c.messages.poll(200, TimeUnit.MILLISECONDS) != null) {
      // discard backlog
    }
  }

  private JsonObject awaitMessageWithId(WsClient client, String expectedId)
      throws InterruptedException {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
    while (System.nanoTime() < deadline) {
      String payload = client.messages.poll(250, TimeUnit.MILLISECONDS);
      if (payload == null || payload.isBlank()) {
        continue;
      }
      JsonObject parsed = Json.createReader(new StringReader(payload)).readObject();
      String receivedId = parsed.getString("id", null);
      if (expectedId.equals(receivedId)) {
        return parsed;
      }
    }
    return null;
  }

  static class WsClient extends Endpoint {
    final BlockingQueue<String> messages = new LinkedBlockingQueue<>();

    @Override
    public void onOpen(Session session, EndpointConfig config) {
      session.addMessageHandler(String.class, messages::add);
      session.getAsyncRemote().sendText("{\"t\":\"hello\",\"cursor\":0}");
    }
  }

  @Test
  @TestSecurity(
      user = "admin",
      roles = {"admin"})
  public void broadcastEndpointBroadcastsToWsClients() throws Exception {
    WsClient c1 = connect();
    WsClient c2 = connect();
    // drain hello-ack and backlog
    c1.messages.poll(5, TimeUnit.SECONDS);
    c2.messages.poll(5, TimeUnit.SECONDS);
    drain(c1);
    drain(c2);
    String uniqueType = "ANN" + java.util.UUID.randomUUID();
    Map<String, Object> body =
        Map.of(
            "type", uniqueType,
            "title", "t",
            "message", "m");
    String id =
        given()
            .contentType(ContentType.JSON)
            .body(body)
            .when()
            .post("/admin/api/notifications/broadcast")
            .then()
            .statusCode(200)
            .extract()
            .path("id");
    JsonObject j1 = awaitMessageWithId(c1, id);
    JsonObject j2 = awaitMessageWithId(c2, id);
    assertNotNull(j1);
    assertNotNull(j2);
    assertEquals(id, j1.getString("id", null));
    assertEquals(id, j2.getString("id", null));

    String latestJson =
        given()
            .when()
            .get("/admin/api/notifications/latest?limit=10")
            .then()
            .statusCode(200)
            .extract()
            .asString();
    JsonArray arr = Json.createReader(new StringReader(latestJson)).readArray();
    boolean found =
        arr.stream()
            .map(v -> ((JsonObject) v).getString("id", null))
            .filter(Objects::nonNull)
            .anyMatch(id::equals);
    assertTrue(found);
    service.removeById(id);
  }

  @Test
  @TestSecurity(
      user = "admin",
      roles = {"admin"})
  public void clearEndpointRemovesAll() {
    Map<String, Object> body =
        Map.of(
            "type", "TMP",
            "title", "t",
            "message", "m");
    given()
        .contentType(ContentType.JSON)
        .body(body)
        .when()
        .post("/admin/api/notifications/broadcast")
        .then()
        .statusCode(200);
    assertFalse(service.latest(10).isEmpty());
    given().when().delete("/admin/api/notifications").then().statusCode(204);
    assertTrue(service.latest(10).isEmpty());
  }

  @Test
  @TestSecurity(
      user = "admin",
      roles = {"admin"})
  public void deleteRemovesFromBacklog() throws Exception {
    String uniqueType = "ANN" + java.util.UUID.randomUUID();
    Map<String, Object> body =
        Map.of(
            "type", uniqueType,
            "title", "to-delete",
            "message", "x");
    String id =
        given()
            .contentType(ContentType.JSON)
            .body(body)
            .when()
            .post("/admin/api/notifications/broadcast")
            .then()
            .statusCode(200)
            .extract()
            .path("id");
    given().when().delete("/admin/api/notifications/" + id).then().statusCode(204);

    WsClient c = connect();
    c.messages.poll(5, TimeUnit.SECONDS); // hello-ack
    List<String> msgs = new ArrayList<>();
    String m;
    while ((m = c.messages.poll(1, TimeUnit.SECONDS)) != null) {
      msgs.add(m);
    }
    boolean exists =
        msgs.stream()
            .map(str -> Json.createReader(new StringReader(str)).readObject().getString("id", null))
            .filter(Objects::nonNull)
            .anyMatch(id::equals);
    assertFalse(exists);
  }

  @Test
  @TestSecurity(
      user = "admin",
      roles = {"admin"})
  public void broadcastRejectsRemovedEventAudienceTargeting() {
    Map<String, Object> body =
        Map.of(
            "type", "ANNOUNCEMENT",
            "title", "t",
            "message", "m",
            "audience", "cfp",
            "eventId", "legacy-event");
    given()
        .contentType(ContentType.JSON)
        .body(body)
        .when()
        .post("/admin/api/notifications/broadcast")
        .then()
        .statusCode(400);
    assertTrue(service.latest(10).isEmpty());
  }

  @Test
  public void legacyTargetedNotificationsAreNotReplayedToClients() throws Exception {
    GlobalNotification legacy = new GlobalNotification();
    legacy.id = "legacy-targeted-" + java.util.UUID.randomUUID();
    legacy.type = "ANNOUNCEMENT";
    legacy.title = "t";
    legacy.message = "m";
    legacy.dedupeKey = legacy.id;
    legacy.audience = "staff";
    legacy.eventId = "legacy-event";
    assertTrue(service.enqueue(legacy));

    WsClient c = connect();
    assertNull(awaitMessageWithId(c, legacy.id));
  }

  @Test
  public void dedupePreventsDuplicates() {
    GlobalNotification n = new GlobalNotification();
    n.id = "dedupe1";
    n.type = "TEST";
    n.title = "t";
    n.message = "m";
    n.dedupeKey = "dk";
    assertTrue(service.enqueue(n));
    // second enqueue within window should be deduped
    assertFalse(service.enqueue(n));

    GlobalNotification n2 = new GlobalNotification();
    n2.id = "dedupe2";
    n2.type = "TEST";
    n2.title = "t";
    n2.message = "m";
    n2.dedupeKey = "dk";
    n2.createdAt = n.createdAt + GlobalNotificationConfig.dedupeWindow.toMillis() + 1;
    // after the dedupe window it should be accepted again
    assertTrue(service.enqueue(n2));

    service.removeById("dedupe1");
    service.removeById("dedupe2");
  }
}
