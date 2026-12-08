package com.scanales.homedir.service;

import com.scanales.homedir.model.QuestClass;
import com.scanales.homedir.model.UserProfile;
import jakarta.annotation.PostConstruct;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Predicate;
import org.jboss.logging.Logger;

@ApplicationScoped
public class UserProfileService {

  private static final Logger LOG = Logger.getLogger(UserProfileService.class);

  @Inject PersistenceService persistence;

  private final Map<String, UserProfile> profiles = new ConcurrentHashMap<>();

  /**
   * Serializes every mutation of stored profiles and the snapshot handed to the persistence writer.
   * Reads stay lock-free through the concurrent map. One lock for all users (rather than one per
   * user) keeps each deep-copied snapshot consistent across profiles and schedules snapshots in the
   * same order as the mutations they reflect.
   */
  private final Object mutationLock = new Object();

  @PostConstruct
  void init() {
    try {
      profiles.putAll(persistence.loadUserProfiles());
    } catch (Exception e) {
      LOG.warn("Unable to load user profiles; starting empty", e);
    }
  }

  public Map<String, UserProfile> allProfiles() {
    return Collections.unmodifiableMap(profiles);
  }

  public Optional<UserProfile> find(String userId) {
    if (userId == null || userId.isBlank()) {
      return Optional.empty();
    }
    return Optional.ofNullable(profiles.get(normalize(userId)));
  }

  public UserProfile upsert(String userId, String name, String email) {
    synchronized (mutationLock) {
      UserProfile profile = upsertLocked(userId, name, email);
      persistLocked();
      return profile;
    }
  }

  /**
   * Replaces the stored profile with the given instance. Prefer {@link #mutate} for changes to an
   * existing profile: this method cannot see changes made by other threads between reading the
   * profile and calling it.
   */
  public void update(UserProfile profile) {
    if (profile != null && profile.getUserId() != null) {
      synchronized (mutationLock) {
        profiles.put(normalize(profile.getUserId()), profile);
        persistLocked();
      }
    }
  }

  /**
   * Applies {@code mutation} to the stored profile of {@code userId} while holding the profile
   * mutation lock, so check-and-apply sequences are atomic against every other profile mutation.
   * The mutation returns {@code true} when it changed the profile, and only then is a snapshot
   * persisted. A mutation must validate before it changes anything: if it throws, nothing is
   * persisted and the exception propagates to the caller.
   *
   * @return {@code false} when the profile does not exist or the mutation reported no change
   */
  public boolean mutate(String userId, Predicate<UserProfile> mutation) {
    if (userId == null || userId.isBlank() || mutation == null) {
      return false;
    }
    synchronized (mutationLock) {
      UserProfile profile = profiles.get(normalize(userId));
      if (profile == null || !mutation.test(profile)) {
        return false;
      }
      persistLocked();
      return true;
    }
  }

  /**
   * Like {@link #mutate}, but first creates the profile when it does not exist, using {@code
   * userId} as name and email. A newly created profile is persisted even when the mutation reports
   * no change.
   *
   * @return whether the mutation reported a change
   */
  public boolean mutateOrCreate(String userId, Predicate<UserProfile> mutation) {
    if (userId == null || userId.isBlank() || mutation == null) {
      return false;
    }
    synchronized (mutationLock) {
      UserProfile profile = profiles.get(normalize(userId));
      boolean created = profile == null;
      if (created) {
        profile = upsertLocked(userId, userId, userId);
      }
      boolean changed = mutation.test(profile);
      if (changed || created) {
        persistLocked();
      }
      return changed;
    }
  }

  /**
   * Adds XP, class XP and a history entry to {@code profile}. Only call this on a stored profile
   * from inside {@link #mutate} or {@link #mutateOrCreate}, which hold the mutation lock.
   *
   * @return whether the profile changed
   */
  public static boolean applyXp(
      UserProfile profile, int amount, String reason, QuestClass questClass) {
    if (profile == null || amount == 0) {
      return false;
    }
    profile.setCurrentXp(Math.max(0, profile.getCurrentXp() + amount));
    if (amount > 0 && questClass != null) {
      profile.addClassXp(questClass, amount);
    }
    profile.addHistoryItem(
        new UserProfile.QuestHistoryItem(reason, amount, LocalDate.now().toString()));
    return true;
  }

  public UserProfile updateQuestClass(String userId, QuestClass questClass) {
    if (userId == null) return null;
    mutate(
        userId,
        profile -> {
          profile.setQuestClass(questClass);
          return true;
        });
    return find(userId).orElse(null);
  }

  public UserProfile addXp(String userId, int amount, String reason) {
    return addXp(userId, amount, reason, null);
  }

  public UserProfile addXp(String userId, int amount, String reason, QuestClass questClass) {
    if (userId == null) return null;
    mutateOrCreate(userId, profile -> applyXp(profile, amount, reason, questClass));
    return find(userId).orElse(null);
  }

  public UserProfile linkGithub(
      String userId, String name, String email, UserProfile.GithubAccount githubAccount) {

    UserProfile.GithubAccount updated =
        new UserProfile.GithubAccount(
            githubAccount.login(),
            githubAccount.profileUrl(),
            githubAccount.avatarUrl(),
            githubAccount.id(),
            githubAccount.linkedAt() != null ? githubAccount.linkedAt() : Instant.now());
    synchronized (mutationLock) {
      UserProfile profile = upsertLocked(userId, name, email);
      profile.setGithub(updated);
      persistLocked();
      return profile;
    }
  }

  public UserProfile linkDiscord(
      String userId, String name, String email, UserProfile.DiscordAccount discordAccount) {
    UserProfile.DiscordAccount updated =
        new UserProfile.DiscordAccount(
            normalizeDiscordId(discordAccount.id()),
            discordAccount.handle(),
            discordAccount.profileUrl(),
            discordAccount.avatarUrl(),
            discordAccount.linkedAt() != null ? discordAccount.linkedAt() : Instant.now());
    synchronized (mutationLock) {
      UserProfile profile = upsertLocked(userId, name, email);
      profile.setDiscord(updated);
      persistLocked();
      return profile;
    }
  }

  public UserProfile unlinkDiscord(String userId) {
    if (userId == null) {
      return null;
    }
    mutate(
        userId,
        profile -> {
          profile.setDiscord(null);
          return true;
        });
    return find(userId).orElse(null);
  }

  public UserProfile updateLocale(String userId, String locale) {
    if (userId == null) return null;
    mutate(
        userId,
        profile -> {
          profile.setPreferredLocale(locale);
          return true;
        });
    return find(userId).orElse(null);
  }

  public Optional<UserProfile> findByGithubLogin(String githubLogin) {
    if (githubLogin == null || githubLogin.isBlank()) {
      return Optional.empty();
    }
    return profiles.values().stream()
        .filter(p -> p.getGithub() != null && githubLogin.equalsIgnoreCase(p.getGithub().login()))
        .findFirst();
  }

  public Optional<UserProfile> findByDiscordId(String discordId) {
    String normalized = normalizeDiscordId(discordId);
    if (normalized == null) {
      return Optional.empty();
    }
    return profiles.values().stream()
        .filter(p -> p.getDiscord() != null)
        .filter(p -> normalized.equals(normalizeDiscordId(p.getDiscord().id())))
        .findFirst();
  }

  public Optional<UserProfile> findByEmail(String email) {
    if (email == null || email.isBlank()) {
      return Optional.empty();
    }
    String normalized = normalize(email);
    return profiles.values().stream()
        .filter(p -> p.getEmail() != null)
        .filter(p -> normalized.equals(normalize(p.getEmail())))
        .findFirst();
  }

  public UserProfile activateSpeakerProfile(String userId, String name, String email) {
    synchronized (mutationLock) {
      UserProfile profile = upsertLocked(userId, name, email);
      Instant now = Instant.now();
      UserProfile.SpeakerProfile current = profile.getSpeakerProfile();
      Instant activatedAt =
          current != null && current.activatedAt() != null ? current.activatedAt() : now;
      profile.setSpeakerProfile(
          new UserProfile.SpeakerProfile(
              true,
              current != null ? current.headline() : null,
              current != null ? current.bio() : null,
              current != null ? current.organization() : null,
              current != null ? current.website() : null,
              current != null ? current.linkedin() : null,
              current != null ? current.topicsCsv() : null,
              activatedAt,
              now));
      persistLocked();
      return profile;
    }
  }

  public UserProfile updateSpeakerProfile(
      String userId,
      String headline,
      String bio,
      String organization,
      String website,
      String linkedin,
      List<String> topics) {
    if (userId == null || userId.isBlank()) {
      return null;
    }
    String cleanHeadline = sanitizeText(headline, 120);
    String cleanBio = sanitizeText(bio, 2000);
    String cleanOrganization = sanitizeText(organization, 120);
    String cleanWebsite = sanitizeUrl(website);
    String cleanLinkedin = sanitizeUrl(linkedin);
    String topicsCsv = normalizeTopicsCsv(topics);
    mutateOrCreate(
        userId,
        profile -> {
          UserProfile.SpeakerProfile current = profile.getSpeakerProfile();
          Instant activatedAt = current != null ? current.activatedAt() : null;
          boolean active = current != null && current.active();
          profile.setSpeakerProfile(
              new UserProfile.SpeakerProfile(
                  active,
                  cleanHeadline,
                  cleanBio,
                  cleanOrganization,
                  cleanWebsite,
                  cleanLinkedin,
                  topicsCsv,
                  activatedAt,
                  Instant.now()));
          return true;
        });
    return find(userId).orElse(null);
  }

  /** Returns the stored profile, creating it when absent. Caller must hold the mutation lock. */
  private UserProfile upsertLocked(String userId, String name, String email) {
    String key = normalize(userId);
    UserProfile profile = profiles.computeIfAbsent(key, k -> new UserProfile(k, name, email, null));
    if (name != null && !name.isBlank()) {
      profile.setName(name);
    }
    if (email != null && !email.isBlank()) {
      profile.setEmail(email);
    }
    return profile;
  }

  /**
   * Hands a deep copy of every profile to the asynchronous writer. Caller must hold the mutation
   * lock, so the writer never serializes collections that request threads are changing.
   */
  private void persistLocked() {
    try {
      Map<String, UserProfile> snapshot = new HashMap<>();
      profiles.forEach((key, profile) -> snapshot.put(key, profile.copy()));
      persistence.saveUserProfiles(snapshot);
    } catch (Exception e) {
      LOG.error("Failed to persist user profiles", e);
    }
  }

  private String normalize(String id) {
    return id == null ? null : id.trim().toLowerCase();
  }

  private String normalizeDiscordId(String id) {
    if (id == null) {
      return null;
    }
    String normalized = id.trim().toLowerCase();
    return normalized.isBlank() ? null : normalized;
  }

  private static String sanitizeText(String raw, int maxLength) {
    if (raw == null) {
      return null;
    }
    String normalized = raw.trim().replaceAll("\\s+", " ");
    if (normalized.isBlank()) {
      return null;
    }
    if (normalized.length() > maxLength) {
      normalized = normalized.substring(0, maxLength).trim();
    }
    return normalized.isBlank() ? null : normalized;
  }

  private static String sanitizeUrl(String raw) {
    String value = sanitizeText(raw, 500);
    if (value == null) {
      return null;
    }
    String lower = value.toLowerCase();
    if (!(lower.startsWith("https://") || lower.startsWith("http://"))) {
      return null;
    }
    return value;
  }

  private static String normalizeTopicsCsv(List<String> topics) {
    if (topics == null || topics.isEmpty()) {
      return null;
    }
    LinkedHashSet<String> normalized = new LinkedHashSet<>();
    for (String topic : topics) {
      String item = sanitizeText(topic, 40);
      if (item != null) {
        normalized.add(item);
      }
      if (normalized.size() >= 8) {
        break;
      }
    }
    if (normalized.isEmpty()) {
      return null;
    }
    return String.join(", ", new ArrayList<>(normalized));
  }
}
