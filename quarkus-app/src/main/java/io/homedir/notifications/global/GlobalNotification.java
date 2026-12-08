package io.homedir.notifications.global;

/** DTO for a global notification. */
public class GlobalNotification {
  public String id; // ULID/UUID
  public String type; // e.g. AGENDA_UPDATED
  public String category; // "event" | "break" | "talk" | "announcement"
  public String eventId; // optional
  public String talkId; // optional (required for category=break)
  public String title;
  public String message;
  public String targetUrl; // optional link for client navigation
  public long createdAt; // epoch millis
  public String dedupeKey; // hash(type|eventId|timeSlot)
  public Long expiresAt; // optional
  public boolean test; // simulation flag

  /**
   * Legacy event audience ("cfp,cfv,staff"). Kept so persisted notifications still deserialize;
   * targeted notifications are no longer delivered.
   */
  @Deprecated public String audience;
}
