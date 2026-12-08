package io.homedir.notifications.global;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.websocket.Session;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedDeque;

/**
 * Service managing global notifications in a ring buffer and broadcasting them to WebSocket
 * clients.
 */
@ApplicationScoped
public class GlobalNotificationService {
  private final Deque<GlobalNotification> buffer = new ConcurrentLinkedDeque<>();
  private final java.util.concurrent.ConcurrentHashMap<String, Long> dedupe =
      new java.util.concurrent.ConcurrentHashMap<>();
  private final Set<Session> sessions = ConcurrentHashMap.newKeySet();
  private final ConcurrentHashMap<Session, Set<String>> sessionUsers = new ConcurrentHashMap<>();

  @Inject GlobalNotificationRepository repo;
  @Inject NotificationAudienceResolver audienceResolver;

  public GlobalNotificationService() {}

  @jakarta.annotation.PostConstruct
  void init() {
    buffer.addAll(repo.load());
  }

  public boolean enqueue(GlobalNotification n) {
    if (!GlobalNotificationConfig.enabled) {
      return false;
    }
    n.createdAt = n.createdAt == 0 ? Instant.now().toEpochMilli() : n.createdAt;
    long now = n.createdAt;
    Long last = dedupe.put(n.dedupeKey, now);
    if (last != null && now - last < GlobalNotificationConfig.dedupeWindow.toMillis()) {
      return false; // already processed within window
    }
    cleanupDedupe(now);
    buffer.addLast(n);
    while (buffer.size() > GlobalNotificationConfig.bufferSize) {
      buffer.removeFirst();
    }
    repo.save(buffer);
    broadcast(n);
    return true;
  }

  public void broadcast(GlobalNotification n) {
    String json = Json.message("notif", n);
    Map<String, Set<String>> audienceCache = new HashMap<>();
    for (Session s : sessions) {
      if (isVisibleTo(n, sessionUsers.getOrDefault(s, Set.of()), audienceCache)) {
        s.getAsyncRemote().sendText(json);
      }
    }
  }

  /** Registers a session bound to the given server-side identity (empty set for anonymous). */
  public void register(Session s, Set<String> userIds) {
    sessions.add(s);
    if (userIds != null && !userIds.isEmpty()) {
      sessionUsers.put(s, Set.copyOf(userIds));
    }
  }

  public void unregister(Session s) {
    sessions.remove(s);
    sessionUsers.remove(s);
  }

  public void sendBacklog(Session s, long cursor) {
    long startOfDay =
        LocalDate.now(ZoneId.systemDefault())
            .atStartOfDay(ZoneId.systemDefault())
            .toInstant()
            .toEpochMilli();
    long effectiveCursor = Math.max(cursor, startOfDay);
    Set<String> userIds = sessionUsers.getOrDefault(s, Set.of());
    Map<String, Set<String>> audienceCache = new HashMap<>();
    buffer.stream()
        .filter(n -> n.createdAt > effectiveCursor)
        .filter(n -> isVisibleTo(n, userIds, audienceCache))
        .sorted(Comparator.comparingLong(n -> n.createdAt))
        .forEach(n -> s.getAsyncRemote().sendText(Json.message("notif", n)));
  }

  /**
   * Whether a notification may be delivered to a session with the given identity. Notifications
   * without an audience are public; audience-targeted ones require an authenticated identity that
   * belongs to the resolved audience. Fails closed when the audience cannot be resolved.
   */
  private boolean isVisibleTo(
      GlobalNotification n, Set<String> userIds, Map<String, Set<String>> audienceCache) {
    if (n.audience == null || n.audience.isBlank()) {
      return true;
    }
    if (userIds.isEmpty()) {
      return false;
    }
    Set<String> audience =
        audienceCache.computeIfAbsent(n.audience + "|" + n.eventId, k -> resolveAudience(n));
    for (String id : userIds) {
      if (audience.contains(id)) {
        return true;
      }
    }
    return false;
  }

  private Set<String> resolveAudience(GlobalNotification n) {
    try {
      return audienceResolver.resolveAudience(n.audience, n.eventId);
    } catch (IllegalArgumentException e) {
      return Set.of();
    }
  }

  /** Return the latest N notifications from the buffer (newest first). */
  public java.util.List<GlobalNotification> latest(int limit) {
    return buffer.stream()
        .sorted((a, b) -> Long.compare(b.createdAt, a.createdAt))
        .limit(Math.max(0, limit))
        .toList();
  }

  /** Remove a notification by id from the buffer. */
  public boolean removeById(String id) {
    boolean removed = buffer.removeIf(n -> n.id != null && n.id.equals(id));
    if (removed) {
      repo.save(buffer);
    }
    return removed;
  }

  /** Clear all notifications from the buffer and reset deduplication state. */
  public void clearAll() {
    buffer.clear();
    dedupe.clear();
    repo.save(buffer);
  }

  private void cleanupDedupe(long now) {
    long window = GlobalNotificationConfig.dedupeWindow.toMillis();
    dedupe.entrySet().removeIf(e -> now - e.getValue() > window);
  }
}

/** Simple JSON utility. */
class Json {
  static String message(String t, GlobalNotification n) {
    jakarta.json.JsonObjectBuilder b = jakarta.json.Json.createObjectBuilder();
    b.add("t", t);
    if (n.id != null) b.add("id", n.id);
    if (n.type != null) b.add("type", n.type);
    if (n.category != null) b.add("category", n.category);
    if (n.eventId != null) b.add("eventId", n.eventId);
    if (n.talkId != null) b.add("talkId", n.talkId);
    if (n.title != null) b.add("title", n.title);
    if (n.message != null) b.add("message", n.message);
    if (n.targetUrl != null) b.add("targetUrl", n.targetUrl);
    b.add("createdAt", n.createdAt);
    if (n.dedupeKey != null) b.add("dedupeKey", n.dedupeKey);
    if (n.expiresAt != null) b.add("expiresAt", n.expiresAt);
    if (n.test) b.add("test", true);
    if (n.audience != null) b.add("audience", n.audience);
    return b.build().toString();
  }
}
