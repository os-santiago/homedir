package com.scanales.homedir.public_;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.List;
import org.eclipse.microprofile.health.HealthCheck;
import org.eclipse.microprofile.health.HealthCheckResponse;
import org.eclipse.microprofile.health.HealthCheckResponse.Status;
import org.junit.jupiter.api.Test;

/**
 * Deterministic unit tests for the total-deadline behavior of {@link
 * HealthResource#runWithDeadline}. These use injected slow/failing checks instead of real network
 * dependencies, so they are fast and repeatable (issue #1578).
 */
class HealthResourceDeadlineTest {

  // A check that blocks for 30s, simulating a stalled external dependency.
  // Named class (not lambda) so getSimpleName() is stable when the deadline
  // fires before the check returns — that is the name runWithDeadline reports
  // for a timed-out check.
  static final class StalledCheck implements HealthCheck {
    @Override
    public HealthCheckResponse call() {
      try {
        Thread.sleep(Duration.ofSeconds(30).toMillis());
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }
      return HealthCheckResponse.named("StalledCheck").up().build();
    }
  }

  static final class FastCheck implements HealthCheck {
    @Override
    public HealthCheckResponse call() {
      return HealthCheckResponse.named("FastCheck").up().build();
    }
  }

  private static HealthCheckResponse byName(List<HealthCheckResponse> results, String name) {
    return results.stream()
        .filter(r -> r.getName().equals(name))
        .findFirst()
        .orElseThrow(() -> new AssertionError("missing check: " + name));
  }

  @Test
  void stalledCheckIsReportedDownWithTimeoutReasonWithinDeadline() {
    // One check stalls far longer than the deadline; the call must still return
    // within the budget and mark that check DOWN with reason=timeout.
    List<HealthCheck> checks = List.of(new FastCheck(), new StalledCheck());

    long start = System.nanoTime();
    List<HealthCheckResponse> results =
        HealthResource.runWithDeadline(checks, Duration.ofMillis(500));
    long elapsedMs = (System.nanoTime() - start) / 1_000_000;

    assertTrue(
        elapsedMs < 3_000,
        "response must come back near the deadline, not the stalled dependency timeout; was "
            + elapsedMs
            + "ms");

    HealthCheckResponse fast = byName(results, "FastCheck");
    assertEquals(Status.UP, fast.getStatus());

    HealthCheckResponse stalled = byName(results, "StalledCheck");
    assertEquals(Status.DOWN, stalled.getStatus());
    assertEquals(
        "timeout",
        stalled.getData().orElseThrow().get("reason"),
        "a check that misses the deadline must report data.reason=timeout");
  }

  @Test
  void allChecksCompleteWithinDeadlineAreReportedAsIs() {
    List<HealthCheck> checks = List.of(new FastCheck(), new FastCheck(), new FastCheck());

    List<HealthCheckResponse> results =
        HealthResource.runWithDeadline(checks, Duration.ofSeconds(5));

    assertEquals(3, results.size());
    assertTrue(results.stream().allMatch(r -> r.getStatus() == Status.UP));
  }

  @Test
  void repeatedCallsAgainstStalledDependencyDoNotBlockPastDeadline() {
    // AC4: repeated health requests against a stalled dependency must each return
    // promptly rather than accumulate blocked threads past the deadline.
    List<HealthCheck> checks = List.of(new StalledCheck());

    long start = System.nanoTime();
    for (int i = 0; i < 10; i++) {
      List<HealthCheckResponse> results =
          HealthResource.runWithDeadline(checks, Duration.ofMillis(300));
      assertEquals(Status.DOWN, byName(results, "StalledCheck").getStatus());
    }
    long elapsedMs = (System.nanoTime() - start) / 1_000_000;

    assertTrue(
        elapsedMs < 10_000,
        "10 repeated calls must each honor the deadline, not each wait the 30s stall; total was "
            + elapsedMs
            + "ms");
  }
}
