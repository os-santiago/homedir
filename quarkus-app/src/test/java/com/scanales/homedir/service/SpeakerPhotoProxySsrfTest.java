package com.scanales.homedir.service;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpServer;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.net.http.HttpClient;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Predicate;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** SSRF rules for the speaker photo proxy (issue #1528). No test reaches the internet. */
public class SpeakerPhotoProxySsrfTest {

  private static final Duration TIMEOUT = Duration.ofSeconds(5);
  private static final byte[] PNG_BYTES = {
    (byte) 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 0, 0, 0, 0x0D
  };

  @TempDir Path tempDir;

  private HttpServer server;
  private final Map<String, AtomicInteger> hits = new ConcurrentHashMap<>();
  private HttpClient client;

  @BeforeEach
  void startServer() throws Exception {
    server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
    redirect("/start", "/internal");
    redirect("/to-metadata", "https://169.254.169.254/latest/meta-data/");
    redirect("/r1", "/r2");
    redirect("/r2", "/image");
    redirect("/loop", "/loop");
    respond("/internal", 200, "internal-secret".getBytes(StandardCharsets.UTF_8));
    respond("/image", 200, PNG_BYTES);
    server.start();
    client = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();
  }

  @AfterEach
  void stopServer() {
    server.stop(0);
  }

  // --- address classification -------------------------------------------------------------

  @ParameterizedTest
  @ValueSource(
      strings = {
        "0.0.0.0", // unspecified
        "0.1.2.3", // this network
        "127.0.0.1", // loopback
        "127.8.9.10",
        "10.1.2.3", // RFC 1918
        "172.16.0.1",
        "172.31.255.255",
        "192.168.1.1",
        "169.254.169.254", // link-local / cloud metadata
        "169.254.0.1",
        "100.64.0.1", // CGNAT
        "100.127.255.254",
        "192.0.0.1", // IETF protocol assignments
        "198.18.0.1", // benchmarking
        "224.0.0.1", // multicast
        "240.0.0.1", // reserved
        "255.255.255.255", // broadcast
        "::", // unspecified
        "::1", // loopback
        "fe80::1", // link-local
        "febf::1",
        "fc00::1", // unique local
        "fd12:3456:789a::1",
        "fec0::1", // deprecated site-local
        "ff02::1", // multicast
        "::ffff:169.254.169.254", // IPv4-mapped (JDK normalizes to IPv4)
        "::ffff:127.0.0.1",
      })
  void nonPublicAddressesAreBlocked(String literal) throws Exception {
    assertTrue(SpeakerPhotoProxyService.isBlockedAddress(InetAddress.getByName(literal)), literal);
  }

  @Test
  void ipv4MappedAndCompatibleIpv6AreBlocked() throws Exception {
    byte[] mapped = new byte[16];
    mapped[10] = (byte) 0xff;
    mapped[11] = (byte) 0xff;
    mapped[12] = (byte) 169;
    mapped[13] = (byte) 254;
    mapped[14] = (byte) 169;
    mapped[15] = (byte) 254;
    assertTrue(
        SpeakerPhotoProxyService.isBlockedAddress(Inet6Address.getByAddress(null, mapped, -1)));

    byte[] compatible = new byte[16];
    compatible[12] = 8;
    compatible[13] = 8;
    compatible[14] = 8;
    compatible[15] = 8;
    assertTrue(
        SpeakerPhotoProxyService.isBlockedAddress(Inet6Address.getByAddress(null, compatible, -1)));
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "8.8.8.8",
        "140.82.112.3",
        "100.63.255.255", // just below CGNAT
        "100.128.0.1", // just above CGNAT
        "172.15.255.255", // just outside 172.16/12
        "172.32.0.1",
        "169.253.0.1",
        "198.20.0.1",
        "223.255.255.254",
        "2607:f8b0:4004:800::2001",
        "2001:4860:4860::8888",
      })
  void publicAddressesAreAllowed(String literal) throws Exception {
    assertFalse(SpeakerPhotoProxyService.isBlockedAddress(InetAddress.getByName(literal)), literal);
  }

  @Test
  void nullAddressIsBlocked() {
    assertTrue(SpeakerPhotoProxyService.isBlockedAddress(null));
  }

  // --- URL validation ---------------------------------------------------------------------

  @Test
  void allowListedHostResolvingToPublicAddressIsAllowed() {
    assertTrue(
        SpeakerPhotoProxyService.isAllowedUri(
            URI.create("https://avatars.githubusercontent.com/u/1?v=4"),
            resolvingTo("140.82.112.3")));
  }

  @Test
  void allowListedHostResolvingToMetadataAddressIsRejected() {
    assertFalse(
        SpeakerPhotoProxyService.isAllowedUri(
            URI.create("https://i.imgur.com/x.png"), resolvingTo("169.254.169.254")));
  }

  @Test
  void allowListedHostWithAnyNonPublicAddressIsRejected() {
    assertFalse(
        SpeakerPhotoProxyService.isAllowedUri(
            URI.create("https://i.imgur.com/x.png"), resolvingTo("151.101.1.1", "100.64.0.7")));
    assertFalse(
        SpeakerPhotoProxyService.isAllowedUri(
            URI.create("https://i.imgur.com/x.png"), resolvingTo("2a04:4e42::1", "fd00::1")));
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "http://i.imgur.com/x.png", // not HTTPS
        "https://evil.example.com/x.png", // not allow-listed
        "https://169.254.169.254/latest/meta-data/",
        "https://i.imgur.com.evil.example/x.png",
        "file:///etc/passwd",
      })
  void disallowedUrlsAreRejected(String url) {
    assertFalse(SpeakerPhotoProxyService.isAllowedUri(URI.create(url), resolvingTo("8.8.8.8")));
  }

  @Test
  void unresolvableHostIsRejected() {
    assertFalse(
        SpeakerPhotoProxyService.isAllowedUri(
            URI.create("https://i.imgur.com/x.png"),
            host -> {
              throw new UnknownHostException(host);
            }));
  }

  // --- redirect handling ------------------------------------------------------------------

  @Test
  void redirectToBlockedTargetIsNotRequested() throws Exception {
    URI start = local("/start");
    Predicate<URI> onlyStart = start::equals;

    HttpResponse<Path> response = fetch(start, onlyStart, 3);

    assertNull(response);
    assertEquals(1, hitCount("/start"));
    assertEquals(0, hitCount("/internal"), "blocked redirect target must not be requested");
  }

  @Test
  void allowListedHostRedirectingToMetadataEndpointIsRejected() throws Exception {
    URI start = local("/to-metadata");
    // First hop stands in for an allow-listed host; later hops use the production rules.
    Predicate<URI> validator =
        uri ->
            uri.equals(start) || SpeakerPhotoProxyService.isAllowedUri(uri, resolvingTo("8.8.8.8"));

    assertNull(fetch(start, validator, 3));
    assertEquals(1, hitCount("/to-metadata"));
  }

  @Test
  void validRedirectChainIsFollowedAndOnlyFinalBodyIsStored() throws Exception {
    Path target = tempDir.resolve("photo.tmp");

    HttpResponse<Path> response =
        SpeakerPhotoProxyService.fetchFollowingRedirects(
            client, local("/r1"), uri -> true, target, TIMEOUT, 3);

    assertNotNull(response);
    assertEquals(200, response.statusCode());
    assertEquals("/image", response.uri().getPath());
    assertArrayEquals(PNG_BYTES, Files.readAllBytes(target));
  }

  @Test
  void redirectLimitIsEnforced() throws Exception {
    assertNull(fetch(local("/loop"), uri -> true, 3));
    assertEquals(4, hitCount("/loop"), "initial request plus 3 redirects, then stop");
  }

  @Test
  void zeroRedirectLimitRefusesAnyRedirect() throws Exception {
    assertNull(fetch(local("/r1"), uri -> true, 0));
    assertEquals(0, hitCount("/r2"));
  }

  @Test
  void invalidFirstHopSendsNoRequest() throws Exception {
    assertNull(fetch(local("/image"), uri -> false, 3));
    assertEquals(0, hitCount("/image"));
  }

  @Test
  void productionRedirectLimitIsSmall() {
    assertTrue(SpeakerPhotoProxyService.MAX_REDIRECTS > 0);
    assertTrue(SpeakerPhotoProxyService.MAX_REDIRECTS <= 5);
  }

  // --- helpers ----------------------------------------------------------------------------

  private HttpResponse<Path> fetch(URI start, Predicate<URI> validator, int maxRedirects)
      throws Exception {
    return SpeakerPhotoProxyService.fetchFollowingRedirects(
        client, start, validator, tempDir.resolve("fetch.tmp"), TIMEOUT, maxRedirects);
  }

  private static SpeakerPhotoProxyService.HostResolver resolvingTo(String... literals) {
    return host -> {
      InetAddress[] out = new InetAddress[literals.length];
      for (int i = 0; i < literals.length; i++) {
        out[i] = InetAddress.getByName(literals[i]); // IP literals: no DNS lookup
      }
      return out;
    };
  }

  private URI local(String path) {
    return URI.create("http://127.0.0.1:" + server.getAddress().getPort() + path);
  }

  private int hitCount(String path) {
    AtomicInteger counter = hits.get(path);
    return counter == null ? 0 : counter.get();
  }

  private void redirect(String path, String location) {
    server.createContext(
        path,
        exchange -> {
          if (!exchange.getRequestURI().getPath().equals(path)) {
            exchange.sendResponseHeaders(404, -1);
            exchange.close();
            return;
          }
          hits.computeIfAbsent(path, p -> new AtomicInteger()).incrementAndGet();
          exchange.getResponseHeaders().add("Location", location);
          byte[] body = "redirect-body".getBytes(StandardCharsets.UTF_8);
          exchange.sendResponseHeaders(302, body.length);
          exchange.getResponseBody().write(body);
          exchange.close();
        });
  }

  private void respond(String path, int status, byte[] body) {
    server.createContext(
        path,
        exchange -> {
          if (!exchange.getRequestURI().getPath().equals(path)) {
            exchange.sendResponseHeaders(404, -1);
            exchange.close();
            return;
          }
          hits.computeIfAbsent(path, p -> new AtomicInteger()).incrementAndGet();
          exchange.sendResponseHeaders(status, body.length);
          exchange.getResponseBody().write(body);
          exchange.close();
        });
  }
}
