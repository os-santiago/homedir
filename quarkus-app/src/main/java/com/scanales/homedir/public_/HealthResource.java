package com.scanales.homedir.public_;

import jakarta.annotation.security.PermitAll;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.stream.Collectors;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.eclipse.microprofile.health.HealthCheck;
import org.eclipse.microprofile.health.HealthCheckResponse;
import org.eclipse.microprofile.health.HealthCheckResponse.Status;
import org.eclipse.microprofile.health.Liveness;
import org.eclipse.microprofile.health.Readiness;

@Path("/health")
@ApplicationScoped
public class HealthResource {

  @Inject @Liveness Instance<HealthCheck> livenessChecks;

  @Inject @Readiness Instance<HealthCheck> readinessChecks;

  // Total budget for all checks of one route, compatible with deployment probe
  // timeouts. Any check that has not finished by this deadline is reported DOWN
  // with data.reason=timeout, and the response is still returned within it.
  @ConfigProperty(name = "homedir.health.total-timeout", defaultValue = "8s")
  Duration totalTimeout;

  @GET
  @PermitAll
  @Produces(MediaType.APPLICATION_JSON)
  public Response health() {
    return aggregate(getChecks(livenessChecks));
  }

  @GET
  @Path("/ready")
  @PermitAll
  @Produces(MediaType.APPLICATION_JSON)
  public Response ready() {
    return aggregate(getChecks(readinessChecks));
  }

  private Response aggregate(List<HealthCheckResponse> checks) {
    boolean allUp = checks.stream().allMatch(c -> c.getStatus() == Status.UP);
    Map<String, Object> result = new LinkedHashMap<>();
    result.put("status", allUp ? "UP" : "DOWN");
    result.put("checks", checks.stream().map(this::toMap).collect(Collectors.toList()));
    int statusCode = allUp ? 200 : 503;
    return Response.status(statusCode).entity(result).build();
  }

  private Map<String, Object> toMap(HealthCheckResponse check) {
    Map<String, Object> map = new LinkedHashMap<>();
    map.put("name", check.getName());
    map.put("status", check.getStatus() == Status.UP ? "UP" : "DOWN");
    check
        .getData()
        .ifPresent(
            data -> {
              Map<String, Object> dataMap = new LinkedHashMap<>();
              data.forEach((k, v) -> dataMap.put(k, v));
              if (!dataMap.isEmpty()) {
                map.put("data", dataMap);
              }
            });
    return map;
  }

  private List<HealthCheckResponse> getChecks(Instance<HealthCheck> checks) {
    List<HealthCheck> checkList = new ArrayList<>();
    checks.forEach(checkList::add);
    return runWithDeadline(checkList, totalTimeout);
  }

  // Runs all checks concurrently under a single total deadline. A check that has
  // not completed by the deadline is reported DOWN with data.reason=timeout, so
  // the aggregated response always returns within the budget. Package-private
  // and static so it can be unit-tested with injected slow checks, no CDI.
  static List<HealthCheckResponse> runWithDeadline(
      List<HealthCheck> checkList, Duration totalTimeout) {
    if (checkList.isEmpty()) {
      return new ArrayList<>();
    }
    // Dedicated short-lived executor (one thread per check) so health checks do
    // not depend on or contend with the shared ForkJoinPool, which can be
    // saturated under load and delay the response past the deadline.
    ExecutorService executor = Executors.newFixedThreadPool(checkList.size());
    try {
      List<CompletableFuture<HealthCheckResponse>> futures =
          checkList.stream()
              .map(check -> CompletableFuture.supplyAsync(() -> safeCall(check), executor))
              .collect(Collectors.toList());

      // Single shared deadline: remaining budget shrinks as each future is
      // awaited, so the total wait across all checks never exceeds totalTimeout.
      long deadlineNanos = System.nanoTime() + totalTimeout.toNanos();
      List<HealthCheckResponse> results = new ArrayList<>();
      for (int i = 0; i < futures.size(); i++) {
        CompletableFuture<HealthCheckResponse> future = futures.get(i);
        String name = checkList.get(i).getClass().getSimpleName();
        long remaining = deadlineNanos - System.nanoTime();
        try {
          results.add(future.get(Math.max(0, remaining), TimeUnit.NANOSECONDS));
        } catch (TimeoutException e) {
          future.cancel(true);
          results.add(HealthCheckResponse.named(name).down().withData("reason", "timeout").build());
        } catch (Exception e) {
          future.cancel(true);
          results.add(
              HealthCheckResponse.named(name)
                  .down()
                  .withData("error", e.getClass().getSimpleName())
                  .build());
        }
      }
      return results;
    } finally {
      executor.shutdownNow();
    }
  }

  private static HealthCheckResponse safeCall(HealthCheck check) {
    try {
      return check.call();
    } catch (Exception e) {
      return HealthCheckResponse.named(check.getClass().getSimpleName())
          .down()
          .withData("error", e.getMessage())
          .build();
    }
  }
}
