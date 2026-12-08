package com.scanales.homedir.service;

import com.scanales.homedir.challenges.ChallengeService;
import com.scanales.homedir.economy.EconomyService;
import com.scanales.homedir.model.GamificationActivity;
import com.scanales.homedir.model.UserProfile;
import com.scanales.homedir.notifications.Notification;
import com.scanales.homedir.notifications.NotificationService;
import com.scanales.homedir.notifications.NotificationType;
import com.scanales.homedir.reputation.ReputationEngineService;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.time.LocalDate;
import java.util.Locale;
import java.util.ResourceBundle;
import org.jboss.logging.Logger;

@ApplicationScoped
public class GamificationService {

  private static final Logger LOG = Logger.getLogger(GamificationService.class);

  @Inject UserProfileService userProfiles;
  @Inject EconomyService economyService;
  @Inject ChallengeService challengeService;
  @Inject NotificationService notificationService;
  @Inject UsageMetricsService metrics;
  @Inject ReputationEngineService reputationEngineService;

  public boolean award(String userId, GamificationActivity activity) {
    return award(userId, activity, null);
  }

  public boolean award(String userId, GamificationActivity activity, String reference) {
    if (userId == null || userId.isBlank() || activity == null) {
      return false;
    }
    String normalizedUserId = userId.trim().toLowerCase(Locale.ROOT);
    String title = formatTitle(activity, reference);
    // The eligibility checks and the XP grant run as one atomic step under the profile mutation
    // lock, so concurrent identical awards grant exactly once.
    boolean awarded =
        userProfiles.mutateOrCreate(
            normalizedUserId, profile -> checkAndApply(profile, activity, reference, title));
    if (!awarded) {
      return false;
    }
    UserProfile profile = userProfiles.find(normalizedUserId).orElse(null);
    if (profile == null) {
      return true;
    }

    try {
      economyService.rewardFromGamification(
          profile.getUserId(),
          activity.key(),
          activity.xp(),
          reference,
          activity.referenceScoped()
              ? EconomyService.RewardDeduplication.PER_REFERENCE
              : EconomyService.RewardDeduplication.NONE);
    } catch (EconomyService.CapacityException e) {
      LOG.warnf("gamification_reward_blocked user=%s code=%s", profile.getUserId(), e.getMessage());
    } catch (Exception e) {
      LOG.warnf(e, "gamification_reward_failed user=%s", profile.getUserId());
    }
    try {
      ChallengeService.ChallengeActivityResult challengeResult =
          challengeService.recordActivity(profile.getUserId(), activity);
      if (challengeResult != null) {
        challengeResult
            .startedChallengeIds()
            .forEach(
                challengeId -> {
                  metrics.recordFunnelStep("challenge.started");
                  metrics.recordFunnelStep("challenge.started." + challengeId);
                });
        challengeResult
            .completedChallengeIds()
            .forEach(
                challengeId -> {
                  metrics.recordFunnelStep("challenge.completed");
                  metrics.recordFunnelStep("challenge.completed." + challengeId);
                  reputationEngineService.trackQuestCompleted(profile.getUserId(), challengeId);
                  enqueueChallengeCompletionNotification(profile, challengeId);
                });
      }
    } catch (Exception e) {
      LOG.warnf(
          e, "challenge_progress_failed user=%s activity=%s", profile.getUserId(), activity.key());
    }
    try {
      reputationEngineService.trackGamificationActivity(
          profile.getUserId(), activity, normalizeReputationReference(activity, reference));
    } catch (Exception e) {
      LOG.warnf(
          e, "reputation_activity_failed user=%s activity=%s", profile.getUserId(), activity.key());
    }
    return true;
  }

  /**
   * Checks whether {@code activity} may be awarded and, if so, records it on the profile. Runs
   * inside {@link UserProfileService#mutateOrCreate}, which holds the profile mutation lock.
   *
   * @return whether the award was granted
   */
  private static boolean checkAndApply(
      UserProfile profile, GamificationActivity activity, String reference, String title) {
    if (activity.onceEver() && profile.hasHistoryTitle(title)) {
      return false;
    }
    // Reference-scoped activities repeat but target a specific entity, so voting or submitting the
    // same target again is not new activity. The history title already embeds the reference, which
    // is what makes the check exact rather than heuristic. Returning here also stops the challenge
    // and reputation side effects from being replayed.
    if (activity.referenceScoped() && profile.hasHistoryTitle(title)) {
      return false;
    }
    if (activity.oncePerDay()) {
      String today = LocalDate.now().toString();
      String dailyKey = dailyKey(activity, reference);
      if (today.equals(profile.getActivityDailyStamps().get(dailyKey))) {
        return false;
      }
      profile.getActivityDailyStamps().put(dailyKey, today);
      if (activity == GamificationActivity.DAILY_CHECKIN) {
        profile.setLastDailyCheckinDate(today);
      }
    }
    UserProfileService.applyXp(profile, activity.xp(), title, activity.questClass());
    return true;
  }

  private static String formatTitle(GamificationActivity activity, String reference) {
    if (reference == null || reference.isBlank()) {
      return activity.title();
    }
    return activity.title() + " · " + reference.trim();
  }

  private static String dailyKey(GamificationActivity activity, String reference) {
    String key = activity.key();
    if (reference == null || reference.isBlank()) {
      return key;
    }
    return key + ":" + reference.trim().toLowerCase(Locale.ROOT);
  }

  private void enqueueChallengeCompletionNotification(UserProfile profile, String challengeId) {
    if (profile == null || profile.getUserId() == null || profile.getUserId().isBlank()) {
      return;
    }
    String localeCode =
        profile.getPreferredLocale() == null || profile.getPreferredLocale().isBlank()
            ? "es"
            : profile.getPreferredLocale();
    ResourceBundle bundle = localizedBundle(localeCode);
    Notification notification = new Notification();
    notification.userId = profile.getUserId();
    notification.type = NotificationType.SOCIAL;
    notification.talkId = "challenge-completion";
    notification.title = bundleText(bundle, "challenge_notification_title");
    notification.message =
        formatNamed(
            bundleText(bundle, "challenge_notification_message"),
            "title",
            localizedChallengeTitle(challengeId, bundle));
    notification.dedupeKey = "challenge.complete:" + safeChallengeKey(challengeId);
    notificationService.enqueue(notification);
  }

  private ResourceBundle localizedBundle(String localeCode) {
    String normalized = localeCode == null ? "" : localeCode.trim().toLowerCase(Locale.ROOT);
    Locale bundleLocale = normalized.startsWith("es") ? Locale.forLanguageTag("es") : Locale.ROOT;
    return ResourceBundle.getBundle("messages/i18n", bundleLocale);
  }

  private static String bundleText(ResourceBundle bundle, String key) {
    return bundle.containsKey(key) ? bundle.getString(key) : key;
  }

  private static String localizedChallengeTitle(String challengeId, ResourceBundle bundle) {
    if (challengeId == null || challengeId.isBlank()) {
      return "challenge";
    }
    return switch (challengeId) {
      case "community-scout" -> bundleText(bundle, "challenge_community_scout_title");
      case "event-explorer" -> bundleText(bundle, "challenge_event_explorer_title");
      case "open-source-identity" -> bundleText(bundle, "challenge_open_source_identity_title");
      default -> challengeId;
    };
  }

  private static String formatNamed(String pattern, Object... keyValues) {
    String formatted = pattern;
    for (int i = 0; i + 1 < keyValues.length; i += 2) {
      String key = String.valueOf(keyValues[i]);
      String value = String.valueOf(keyValues[i + 1]);
      formatted = formatted.replace("{" + key + "}", value);
    }
    return formatted;
  }

  private static String safeChallengeKey(String challengeId) {
    if (challengeId == null || challengeId.isBlank()) {
      return "challenge";
    }
    return challengeId.trim().toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9._-]", "-");
  }

  private static String normalizeReputationReference(
      GamificationActivity activity, String reference) {
    if (reference != null && !reference.isBlank()) {
      return reference.trim();
    }
    return switch (activity) {
      case HOME_VIEW -> "home";
      case PROFILE_VIEW -> "profile";
      case PUBLIC_PROFILE_VIEW -> "public-profile";
      case GITHUB_LINKED -> "github";
      case DISCORD_LINKED -> "discord";
      case COMMUNITY_MAIN_VIEW -> "community";
      case COMMUNITY_PICKS_VIEW -> "community-picks";
      case COMMUNITY_PROPOSE_VIEW -> "community-propose";
      case LTA_VIEW -> "community-lightning";
      case LTA_THREAD_CREATE -> "lightning-thread";
      case LTA_COMMENT_CREATE -> "lightning-comment";
      case LTA_REACTION -> "lightning-reaction";
      case COMMUNITY_BOARD_VIEW -> "reputation-hub";
      case COMMUNITY_BOARD_MEMBERS_VIEW -> "reputation-members";
      case COMMUNITY_VOTE -> "community-vote";
      case COMMUNITY_REVIEW -> "community-feed";
      case COMMUNITY_SUBMISSION -> "community-submission";
      case COMMUNITY_SUBMISSION_APPROVED -> "community-submission-approved";
      case WARRIOR_EVENTS_EXPLORATION -> "events";
      case EVENT_DIRECTORY_VIEW -> "events-directory";
      case EVENT_VIEW -> "event";
      case VOLUNTEER_VIEW -> "volunteer";
      case PROJECT_VIEW -> "project";
      case BOARD_PROFILE_OPEN -> "community-member";
      case NOTIFICATIONS_CENTER_VIEW -> "notifications";
      case TALK_VIEW -> "talk";
      case AGENDA_VIEW -> "agenda";
      case CFP_SUBMIT -> "cfp-submission";
      case CFP_ACCEPTED -> "cfp-accepted";
      case VOLUNTEER_APPLY -> "volunteer-apply";
      case VOLUNTEER_SELECTED -> "volunteer-selected";
      case VOLUNTEER_LOUNGE_POST -> "volunteer-lounge";
      case VOLUNTEER_WITHDRAW -> "volunteer-withdraw";
      case SESSION_EVALUATION -> "session-evaluation";
      case ACHIEVEMENT_PULL_SHARK -> "achievement-pull-shark";
      case ACHIEVEMENT_PAIR_EXTRAORDINAIRE -> "achievement-pair-extraordinaire";
      case ACHIEVEMENT_YOLO -> "achievement-yolo";
      case ACHIEVEMENT_STARSTRUCK -> "achievement-starstruck";
      case ACHIEVEMENT_QUICKDRAW -> "achievement-quickdraw";
      case ACHIEVEMENT_GALAXY_BRAIN -> "achievement-galaxy-brain";
      case ACHIEVEMENT_PUBLIC_SPONSOR -> "achievement-public-sponsor";
      case ACHIEVEMENT_HEART_ON_SLEEVE -> "achievement-heart-on-sleeve";
      case ACHIEVEMENT_OPEN_SOURCERER -> "achievement-open-sourcerer";
      default -> activity.key();
    };
  }
}
