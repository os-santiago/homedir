package com.scanales.homedir.health;

import jakarta.enterprise.context.ApplicationScoped;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.eclipse.microprofile.health.HealthCheck;
import org.eclipse.microprofile.health.HealthCheckResponse;
import org.eclipse.microprofile.health.Readiness;

/**
 * Readiness check for the OIDC provider.
 *
 * <p>This is a {@link Readiness} check, not a liveness check: an OIDC outage is an external
 * dependency problem that should take the pod out of rotation, never restart a healthy process.
 *
 * <p>When OIDC is disabled (dev/test profiles) the check reports UP with {@code skipped=true} so
 * the response shape stays stable for parsers while making the skip explicit.
 *
 * <p>The reachability probe uses {@code sendAsync().orTimeout()} so a stalled DNS lookup is
 * cancelled at the deadline instead of holding a thread past it.
 */
@Readiness
@ApplicationScoped
public class OidcHealthCheck implements HealthCheck {

  private static final Duration TIMEOUT = Duration.ofSeconds(5);
  private static final String OIDC_DISCOVERY_URL =
      "https://accounts.google.com/.well-known/openid-configuration";

  @ConfigProperty(name = "quarkus.oidc.enabled", defaultValue = "true")
  boolean oidcEnabled;

  private final HttpClient client = HttpClient.newBuilder().connectTimeout(TIMEOUT).build();

  @Override
  public HealthCheckResponse call() {
    if (!oidcEnabled) {
      return HealthCheckResponse.named("oidc-provider")
          .up()
          .withData("skipped", true)
          .withData("reason", "oidc-disabled")
          .build();
    }

    try {
      HttpRequest request =
          HttpRequest.newBuilder()
              .uri(URI.create(OIDC_DISCOVERY_URL))
              .timeout(TIMEOUT)
              .GET()
              .build();
      CompletableFuture<HttpResponse<Void>> future =
          client
              .sendAsync(request, HttpResponse.BodyHandlers.discarding())
              .orTimeout(TIMEOUT.toSeconds(), TimeUnit.SECONDS);
      HttpResponse<Void> response;
      try {
        response = future.join();
      } catch (Exception e) {
        future.cancel(true);
        throw e;
      }
      boolean reachable = response.statusCode() == 200;
      return HealthCheckResponse.named("oidc-provider")
          .status(reachable)
          .withData("url", OIDC_DISCOVERY_URL)
          .withData("statusCode", response.statusCode())
          .build();
    } catch (Exception e) {
      return HealthCheckResponse.named("oidc-provider")
          .down()
          .withData("error", e.getClass().getSimpleName() + ": " + e.getMessage())
          .build();
    }
  }
}
