package com.scanales.homedir.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.scanales.homedir.model.Quest;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Deterministic local-server coverage for bounded remote quest loading (#1577). */
class RemoteQuestSourceTest {

  private static final String VALID_YAML =
      "quests:\n"
          + "  - id: \"q-remote-1\"\n"
          + "    title: \"Remota\"\n"
          + "    xpReward: 10\n"
          + "  - id: \"q-remote-2\"\n"
          + "    title: \"Remota 2\"\n"
          + "    xpReward: 20\n";

  private HttpServer server;
  private String baseUrl;

  @BeforeEach
  void startServer() throws IOException {
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.setExecutor(java.util.concurrent.Executors.newCachedThreadPool());
    server.createContext("/ok", ex -> respond(ex, 200, VALID_YAML));
    server.createContext("/error", ex -> respond(ex, 500, "boom"));
    server.createContext("/malformed", ex -> respond(ex, 200, "quests: [ this is : not yaml"));
    server.createContext("/empty", ex -> respond(ex, 200, "quests: []\n"));
    server.createContext("/big", ex -> respond(ex, 200, VALID_YAML + "#".repeat(5_000)));
    server.createContext(
        "/stall-headers",
        ex -> {
          sleep(5_000);
          respond(ex, 200, VALID_YAML);
        });
    server.createContext(
        "/stall-body",
        ex -> {
          ex.sendResponseHeaders(200, 10_000);
          try (OutputStream out = ex.getResponseBody()) {
            out.write("quests:\n".getBytes(StandardCharsets.UTF_8));
            out.flush();
            sleep(5_000);
          } catch (IOException ignored) {
            // client went away
          }
        });
    server.start();
    baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
  }

  @AfterEach
  void stopServer() {
    server.stop(0);
  }

  private static RemoteQuestSource source() {
    return new RemoteQuestSource(
        Duration.ofMillis(500), Duration.ofMillis(500), Duration.ofMillis(1_000), 1_024);
  }

  private static Optional<List<Quest>> await(
      java.util.concurrent.CompletableFuture<Optional<List<Quest>>> f) throws Exception {
    return f.get(3, TimeUnit.SECONDS);
  }

  @Test
  void loadsValidRemoteContent() throws Exception {
    Optional<List<Quest>> quests = await(source().fetch(baseUrl + "/ok"));
    assertTrue(quests.isPresent());
    assertEquals(2, quests.get().size());
    assertEquals("q-remote-1", quests.get().get(0).id());
  }

  @Test
  void nonSuccessStatusFallsBack() throws Exception {
    assertTrue(await(source().fetch(baseUrl + "/error")).isEmpty());
  }

  @Test
  void malformedOrEmptyContentFallsBack() throws Exception {
    assertTrue(await(source().fetch(baseUrl + "/malformed")).isEmpty());
    assertTrue(await(source().fetch(baseUrl + "/empty")).isEmpty());
  }

  @Test
  void oversizedContentFallsBack() throws Exception {
    assertTrue(await(source().fetch(baseUrl + "/big")).isEmpty());
  }

  @Test
  void stalledHeadersCompleteWithinTheDeadline() throws Exception {
    long start = System.nanoTime();
    assertTrue(await(source().fetch(baseUrl + "/stall-headers")).isEmpty());
    assertTrue(elapsedMillis(start) < 2_500, "stalled headers must not exceed the deadline");
  }

  @Test
  void stalledBodyCompletesWithinTheDeadline() throws Exception {
    long start = System.nanoTime();
    assertTrue(await(source().fetch(baseUrl + "/stall-body")).isEmpty());
    assertTrue(elapsedMillis(start) < 2_500, "stalled body must not exceed the deadline");
  }

  @Test
  void refusedConnectionAndInvalidUrlFallBack() throws Exception {
    int closedPort;
    try (ServerSocket socket = new ServerSocket(0)) {
      closedPort = socket.getLocalPort();
    }
    assertTrue(await(source().fetch("http://127.0.0.1:" + closedPort + "/x")).isEmpty());
    assertTrue(await(source().fetch("not a url")).isEmpty());
  }

  @Test
  void startupServesBundledQuestsWithoutWaitingForAStalledRemote() throws Exception {
    QuestService service = new QuestService();
    service.contentUrl = Optional.of(baseUrl + "/stall-headers");
    service.contentConnectTimeout = Duration.ofMillis(300);
    service.contentRequestTimeout = Duration.ofMillis(300);

    long start = System.nanoTime();
    service.init();
    assertTrue(elapsedMillis(start) < 1_000, "init must not wait on remote content");
    int bundled = service.getQuestBoard().size();
    assertTrue(bundled > 0, "bundled quests must be served immediately");

    assertEquals(Boolean.FALSE, service.refreshFromRemoteAsync().get(3, TimeUnit.SECONDS));
    assertEquals(bundled, service.getQuestBoard().size(), "a failed refresh keeps bundled quests");
  }

  @Test
  void successfulRefreshReplacesBundledQuests() throws Exception {
    QuestService service = new QuestService();
    service.contentUrl = Optional.of(baseUrl + "/ok");
    assertEquals(Boolean.TRUE, service.refreshFromRemoteAsync().get(3, TimeUnit.SECONDS));
    assertEquals(2, service.getQuestBoard().size());
  }

  private static long elapsedMillis(long startNanos) {
    return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
  }

  private static void sleep(long millis) {
    try {
      Thread.sleep(millis);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }

  private static void respond(com.sun.net.httpserver.HttpExchange ex, int status, String body)
      throws IOException {
    byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
    ex.sendResponseHeaders(status, bytes.length);
    try (OutputStream out = ex.getResponseBody()) {
      out.write(bytes);
    } catch (IOException ignored) {
      // client went away
    }
  }
}
