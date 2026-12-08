package com.scanales.homedir.localhost;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.vertx.core.http.HttpConnection;
import io.vertx.core.http.HttpServerRequest;
import io.vertx.core.net.SocketAddress;
import jakarta.ws.rs.core.Response;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link LocalhostAdminApiResource#validateAccess}. They simulate the real TCP peer
 * independently of the forwarded-header-derived {@code request.remoteAddress()}, which a
 * QuarkusTest client running on loopback cannot do.
 */
class LocalhostAdminAccessCheckTest {

  private static final String TOKEN = "unit-test-token";

  private LocalhostAdminApiResource resource;

  @BeforeEach
  void setUp() {
    resource = new LocalhostAdminApiResource();
    resource.adminToken = Optional.of(TOKEN);
    resource.enabled = true;
  }

  private static HttpServerRequest request(
      String socketPeer, String forwardedRemote, Map<String, String> headers) {
    HttpServerRequest request = mock(HttpServerRequest.class);
    HttpConnection connection = mock(HttpConnection.class);
    when(request.connection()).thenReturn(connection);
    when(connection.remoteAddress())
        .thenReturn(socketPeer == null ? null : SocketAddress.inetSocketAddress(40000, socketPeer));
    // What Quarkus exposes after applying (spoofable) X-Forwarded-For when forwarding is enabled.
    when(request.remoteAddress())
        .thenReturn(SocketAddress.inetSocketAddress(40000, forwardedRemote));
    headers.forEach((name, value) -> when(request.getHeader(name)).thenReturn(value));
    return request;
  }

  private static String error(Response response) {
    return (String) ((Map<?, ?>) response.getEntity()).get("error");
  }

  @Test
  void remotePeerSpoofingLoopbackViaXForwardedForIsRejected() {
    HttpServerRequest req =
        request("203.0.113.7", "127.0.0.1", Map.of("X-Forwarded-For", "127.0.0.1"));

    Response response = resource.validateAccess(req, "Bearer " + TOKEN);

    assertEquals(403, response.getStatus());
    assertEquals("localhost_only", error(response));
  }

  @Test
  void remotePeerWithoutHeadersIsRejected() {
    Response response =
        resource.validateAccess(request("203.0.113.7", "203.0.113.7", Map.of()), "Bearer " + TOKEN);

    assertEquals(403, response.getStatus());
    assertEquals("localhost_only", error(response));
  }

  @Test
  void loopbackPeerRelayedByProxyIsRejected() {
    HttpServerRequest req =
        request("127.0.0.1", "203.0.113.7", Map.of("X-Forwarded-For", "203.0.113.7"));

    Response response = resource.validateAccess(req, "Bearer " + TOKEN);

    assertEquals(403, response.getStatus());
    assertEquals("localhost_only", error(response));
  }

  @Test
  void missingSocketPeerIsRejected() {
    Response response =
        resource.validateAccess(request(null, "127.0.0.1", Map.of()), "Bearer " + TOKEN);

    assertEquals(403, response.getStatus());
  }

  @Test
  void loopbackPeerWithValidTokenIsGranted() {
    assertNull(
        resource.validateAccess(request("127.0.0.1", "127.0.0.1", Map.of()), "Bearer " + TOKEN));
  }

  @Test
  void ipv6LoopbackPeerWithValidTokenIsGranted() {
    assertNull(
        resource.validateAccess(
            request("0:0:0:0:0:0:0:1", "0:0:0:0:0:0:0:1", Map.of()), "Bearer " + TOKEN));
  }

  @Test
  void loopbackPeerWithWrongTokenIsRejected() {
    Response response =
        resource.validateAccess(request("127.0.0.1", "127.0.0.1", Map.of()), "Bearer wrong");

    assertEquals(403, response.getStatus());
    assertEquals("invalid_token", error(response));
  }

  @Test
  void loopbackPeerWithMissingTokenIsRejected() {
    Response response = resource.validateAccess(request("127.0.0.1", "127.0.0.1", Map.of()), null);

    assertEquals(401, response.getStatus());
    assertEquals("missing_token", error(response));
  }

  @Test
  void disabledResourceReturnsNotFoundEvenForLegitimateCaller() {
    resource.enabled = false;

    Response response =
        resource.validateAccess(request("127.0.0.1", "127.0.0.1", Map.of()), "Bearer " + TOKEN);

    assertEquals(404, response.getStatus());
  }
}
