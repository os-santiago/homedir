package com.scanales.homedir.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import com.scanales.homedir.model.Quest;
import io.quarkus.logging.Log;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Fetches optional remote quest content with bounded time and size (#1577).
 *
 * <p>Every failure mode (DNS or connect failure, timeout, stalled body, non-200 status, oversized
 * or malformed content) completes with {@link Optional#empty()}, so callers keep serving the
 * bundled quests. The returned future always completes within {@code totalTimeout}.
 */
final class RemoteQuestSource {

  private final ObjectMapper yamlMapper = new ObjectMapper(new YAMLFactory());
  private final HttpClient client;
  private final Duration requestTimeout;
  private final Duration totalTimeout;
  private final int maxBytes;

  RemoteQuestSource(
      Duration connectTimeout, Duration requestTimeout, Duration totalTimeout, int maxBytes) {
    this.client =
        HttpClient.newBuilder()
            .connectTimeout(connectTimeout)
            .followRedirects(HttpClient.Redirect.NORMAL)
            .build();
    this.requestTimeout = requestTimeout;
    this.totalTimeout = totalTimeout;
    this.maxBytes = maxBytes;
  }

  CompletableFuture<Optional<List<Quest>>> fetch(String url) {
    final HttpRequest request;
    try {
      request = HttpRequest.newBuilder(URI.create(url)).timeout(requestTimeout).GET().build();
    } catch (IllegalArgumentException e) {
      Log.warnf("Ignoring invalid quests.content.url: %s", url);
      return CompletableFuture.completedFuture(Optional.empty());
    }

    AtomicReference<InputStream> body = new AtomicReference<>();
    CompletableFuture<Optional<List<Quest>>> result =
        client
            .sendAsync(request, HttpResponse.BodyHandlers.ofInputStream())
            .thenApplyAsync(
                response -> {
                  body.set(response.body());
                  return read(url, response);
                })
            .orTimeout(totalTimeout.toMillis(), TimeUnit.MILLISECONDS)
            .exceptionally(
                error -> {
                  Log.warnf(
                      "Remote quests unavailable (%s); serving bundled quests. Cause: %s",
                      url, rootMessage(error));
                  return Optional.empty();
                });
    // Close a stalled body after the deadline so the reading thread is released.
    result.whenComplete((ignored, error) -> closeQuietly(body.get()));
    return result;
  }

  private Optional<List<Quest>> read(String url, HttpResponse<InputStream> response) {
    try (InputStream in = response.body()) {
      if (response.statusCode() != 200) {
        Log.warnf("Remote quests returned HTTP %d from %s", response.statusCode(), url);
        return Optional.empty();
      }
      byte[] bytes = in.readNBytes(maxBytes + 1);
      if (bytes.length > maxBytes) {
        Log.warnf("Remote quests exceed %d bytes at %s; ignoring", maxBytes, url);
        return Optional.empty();
      }
      QuestService.QuestsYaml data = yamlMapper.readValue(bytes, QuestService.QuestsYaml.class);
      if (data == null || data.quests == null || data.quests.isEmpty()) {
        Log.warnf("Remote quests at %s contain no quests; ignoring", url);
        return Optional.empty();
      }
      return Optional.of(List.copyOf(data.quests));
    } catch (IOException e) {
      Log.warnf("Remote quests at %s could not be read: %s", url, e.getMessage());
      return Optional.empty();
    }
  }

  private static void closeQuietly(InputStream in) {
    if (in == null) {
      return;
    }
    try {
      in.close();
    } catch (IOException ignored) {
      // Best effort: the stream is being discarded.
    }
  }

  private static String rootMessage(Throwable error) {
    Throwable root = error;
    while (root.getCause() != null) {
      root = root.getCause();
    }
    return root.getClass().getSimpleName()
        + (root.getMessage() != null ? ": " + root.getMessage() : "");
  }
}
