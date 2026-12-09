package com.scanales.homedir.health;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.http.HttpClient;
import java.time.Duration;
import org.junit.jupiter.api.Test;

/**
 * Deterministic failure-injection tests for {@link ExternalApiHealthCheck#probe}, covering the
 * three unhealthy-dependency modes from issue #1578: unavailable DNS, connection timeout, and slow
 * response. All targets are reserved addresses so no real network dependency is touched.
 */
class ExternalApiHealthCheckProbeTest {

  private static final Duration SHORT = Duration.ofSeconds(2);

  private HttpClient client() {
    return HttpClient.newBuilder().connectTimeout(SHORT).build();
  }

  @Test
  void unavailableDnsReportsUnreachableWithinDeadline() {
    // RFC 2606 .invalid TLD never resolves — simulates unavailable DNS.
    long start = System.nanoTime();
    boolean ok = ExternalApiHealthCheck.probe(client(), "https://nonexistent.invalid", SHORT);
    long elapsedMs = (System.nanoTime() - start) / 1_000_000;

    assertFalse(ok, "unavailable DNS must report unreachable");
    assertTrue(elapsedMs < 10_000, "must fail promptly, not hang on DNS; was " + elapsedMs + "ms");
  }

  @Test
  void connectionTimeoutReportsUnreachableWithinDeadline() {
    // RFC 5737 TEST-NET-1 address is routable-looking but unreachable, so the
    // connection attempt hangs and must be cancelled at the deadline.
    long start = System.nanoTime();
    boolean ok = ExternalApiHealthCheck.probe(client(), "https://192.0.2.1", SHORT);
    long elapsedMs = (System.nanoTime() - start) / 1_000_000;

    assertFalse(ok, "connection timeout must report unreachable");
    assertTrue(elapsedMs < 10_000, "must be cancelled near the deadline; was " + elapsedMs + "ms");
  }

  @Test
  void slowResponseReportsUnreachableWithinDeadline() {
    // TEST-NET-3 reserved address: the request stalls and orTimeout() must
    // cancel it so the probe returns within the deadline rather than hanging.
    long start = System.nanoTime();
    boolean ok = ExternalApiHealthCheck.probe(client(), "https://203.0.113.1", SHORT);
    long elapsedMs = (System.nanoTime() - start) / 1_000_000;

    assertFalse(ok, "slow/unresponsive dependency must report unreachable");
    assertTrue(
        elapsedMs < 10_000,
        "slow response must not hold past the deadline; was " + elapsedMs + "ms");
  }
}
