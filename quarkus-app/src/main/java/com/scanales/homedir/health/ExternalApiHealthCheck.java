package com.scanales.homedir.health;

import jakarta.enterprise.context.ApplicationScoped;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.eclipse.microprofile.health.HealthCheck;
import org.eclipse.microprofile.health.HealthCheckResponse;
import org.eclipse.microprofile.health.Readiness;

@Readiness
@ApplicationScoped
public class ExternalApiHealthCheck implements HealthCheck {

  private static final Duration TIMEOUT = Duration.ofSeconds(5);
  private static final String GITHUB_API_URL = "https://api.github.com";
  private static final String GITHUB_REPO_URL = "https://api.github.com/repos/os-santiago/homedir";

  private final HttpClient client =
      HttpClient.newBuilder()
          .connectTimeout(TIMEOUT)
          .followRedirects(HttpClient.Redirect.NORMAL)
          .build();

  @Override
  public HealthCheckResponse call() {
    boolean githubOk = checkEndpoint(GITHUB_API_URL, "github-api");
    boolean repoOk = checkEndpoint(GITHUB_REPO_URL, "github-repo");

    boolean allOk = githubOk && repoOk;

    var builder =
        HealthCheckResponse.named("external-apis")
            .status(allOk)
            .withData("githubApi", githubOk ? "reachable" : "unreachable")
            .withData("homedirRepo", repoOk ? "reachable" : "unreachable");

    if (!githubOk) {
      builder.withData("githubApiUrl", GITHUB_API_URL);
    }
    if (!repoOk) {
      builder.withData("homedirRepoUrl", GITHUB_REPO_URL);
    }

    return builder.build();
  }

  private boolean checkEndpoint(String url, String name) {
    return probe(client, url, TIMEOUT);
  }

  // Probes a URL and returns true only if it responds under 500 within the
  // timeout. sendAsync().orTimeout() cancels the request (DNS lookup included)
  // at the deadline so a stalled dependency does not hold a thread past it.
  // Package-private and static so unavailable-DNS, connect-timeout and
  // slow-response modes can be exercised deterministically with reserved
  // addresses, no real network dependency.
  static boolean probe(HttpClient client, String url, Duration timeout) {
    CompletableFuture<HttpResponse<Void>> future = null;
    try {
      HttpRequest request =
          HttpRequest.newBuilder()
              .uri(URI.create(url))
              .timeout(timeout)
              .header("User-Agent", "Homedir-HealthCheck")
              .GET()
              .build();
      future =
          client
              .sendAsync(request, HttpResponse.BodyHandlers.discarding())
              .orTimeout(timeout.toSeconds(), TimeUnit.SECONDS);
      HttpResponse<Void> response = future.join();
      return response.statusCode() < 500;
    } catch (Exception e) {
      if (future != null) {
        future.cancel(true);
      }
      return false;
    }
  }
}
