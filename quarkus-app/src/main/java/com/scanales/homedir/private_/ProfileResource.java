package com.scanales.homedir.private_;

import com.scanales.homedir.cfp.CfpEventConfigService;
import com.scanales.homedir.cfp.CfpSubmission;
import com.scanales.homedir.cfp.CfpSubmissionService;
import com.scanales.homedir.cfp.CfpSubmissionStatus;
import com.scanales.homedir.cfp.CfpTimelinePlanner;
import com.scanales.homedir.cfp.CfpTimelineView;
import com.scanales.homedir.challenges.ChallengeService;
import com.scanales.homedir.community.CommunityBoardService;
import com.scanales.homedir.config.AppMessages;
import com.scanales.homedir.model.GamificationActivity;
import com.scanales.homedir.model.QuestClass;
import com.scanales.homedir.model.QuestProfile;
import com.scanales.homedir.model.Talk;
import com.scanales.homedir.security.RedirectSanitizer;
import com.scanales.homedir.service.EventService;
import com.scanales.homedir.service.GamificationService;
import com.scanales.homedir.service.ProfileReadinessService;
import com.scanales.homedir.service.QuestService;
import com.scanales.homedir.service.UsageMetricsService;
import com.scanales.homedir.service.UserProfileService;
import com.scanales.homedir.service.UserScheduleService;
import com.scanales.homedir.service.UserScheduleService.TalkDetails;
import com.scanales.homedir.util.PaginationGuardrails;
import com.scanales.homedir.volunteers.VolunteerApplication;
import com.scanales.homedir.volunteers.VolunteerApplicationService;
import com.scanales.homedir.volunteers.VolunteerApplicationStatus;
import com.scanales.homedir.volunteers.VolunteerEventConfigService;
import io.quarkus.logging.Log;
import io.quarkus.oidc.runtime.OidcJwtCallerPrincipal;
import io.quarkus.qute.CheckedTemplate;
import io.quarkus.qute.TemplateInstance;
import io.quarkus.qute.i18n.Localized;
import io.quarkus.qute.i18n.MessageBundles;
import io.quarkus.runtime.annotations.RegisterForReflection;
import io.quarkus.security.Authenticated;
import io.quarkus.security.identity.SecurityIdentity;
import jakarta.inject.Inject;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.FormParam;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.ResourceBundle;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.resteasy.reactive.multipart.FileUpload;

@Path("/private/profile")
public class ProfileResource {
  private static final int RESUME_HISTORY_STEP = PaginationGuardrails.DEFAULT_HISTORY_STEP;
  private static final int RESUME_HISTORY_MAX_WINDOW = PaginationGuardrails.MAX_HISTORY_WINDOW;
  private static final int DOMINANT_HYBRID_MARGIN_XP = 5;
  private static final int DOMINANT_HYBRID_MARGIN_PERCENT = 12;

  @CheckedTemplate(requireTypeSafeExpressions = false)
  static class Templates {
    static native TemplateInstance profile(
        String name,
        String givenName,
        String familyName,
        String picture,
        String email,
        String sub,
        java.util.List<EventGroup> groups,
        java.util.Map<String, TalkDetails> info,
        int totalTalks,
        long attendedTalks,
        long ratedTalks,
        com.scanales.homedir.model.UserProfile.GithubAccount github,
        com.scanales.homedir.model.UserProfile.DiscordAccount discord,
        boolean githubLinked,
        boolean discordLinked,
        boolean discordUnlinked,
        String githubError,
        String discordError,
        boolean githubRequired,
        boolean userAuthenticated,
        String userName,
        String userInitial,
        java.util.List<ClassProgress> classProgress,
        QuestClass dominantClass,
        String dominantClassMessage,
        java.util.List<ActivityClassMapping> activityClassMap,
        QuestProfile questProfile,
        int resumeHistoryLimit,
        int resumeHistoryNextLimit,
        boolean resumeHistoryHasMore,
        boolean resumeHistoryAtLimit,
        int questProgressPercent,
        String publicProfileHandle,
        CfpTimelineView cfpTimeline,
        String currentLanguage,
        AppMessages i18n,
        String ogTitle,
        String ogDescription);

    static native TemplateInstance catalog(String name, String currentLanguage, AppMessages i18n);
  }

  /** Display state for per-class progression. */
  public record ClassProgress(
      String value,
      String displayName,
      String emoji,
      String description,
      int xp,
      int level,
      int percentage,
      boolean dominant) {}

  /** Activity category mapped to the class where XP is earned. */
  public record ActivityClassMapping(
      String category, String examples, String className, String actionPath) {}

  private record DominantClassSummary(QuestClass questClass, String message) {}

  /** Talks grouped by day within an event. */
  public record DayGroup(int day, java.util.List<Talk> talks) {}

  public record EventGroup(
      com.scanales.homedir.model.Event event,
      java.util.List<DayGroup> days,
      java.util.List<com.scanales.homedir.model.Speaker> speakers) {}

  public record CfpOverview(
      int total,
      int accepted,
      int underReview,
      int pending,
      int rejected,
      int withdrawn,
      int distinctEvents) {}

  public record CfpSubmissionItem(
      String id,
      String eventId,
      String eventTitle,
      String title,
      String status,
      String updatedAtLabel,
      String assignedBlock,
      String assignedScenario,
      String deliveryStatus,
      String manageUrl) {}

  public record VolunteerOverview(
      int total,
      int selected,
      int underReview,
      int applied,
      int notSelected,
      int withdrawn,
      int distinctEvents) {}

  public record VolunteerApplicationItem(
      String id,
      String eventId,
      String eventTitle,
      String status,
      String updatedAtLabel,
      String manageUrl,
      String loungeUrl) {}

  public record VolunteerEventItem(String eventId, String eventTitle, String applyUrl) {}

  public record ChallengeOverview(
      int total, int completed, int inProgress, int ready, int totalRewardHcoin) {}

  public record ChallengeProfileCard(
      String id,
      int rewardHcoin,
      int completedSteps,
      int totalSteps,
      int progressPercent,
      String state,
      String actionUrl,
      boolean completed,
      String title,
      String description,
      String ctaLabel,
      String statusLabel,
      String rewardLabel,
      String progressLabel) {}

  public record ChallengeCopy(
      String eyebrow,
      String title,
      String intro,
      String homeCta,
      String total,
      String completed,
      String inProgress,
      String ready,
      String rewards,
      String progressLabel,
      String progressPercent,
      String statusCompleted,
      String statusInProgress,
      String statusReady,
      String rewardHcoinPattern,
      String progressStepsPattern,
      String communityScoutTitle,
      String communityScoutDesc,
      String communityScoutCta,
      String eventExplorerTitle,
      String eventExplorerDesc,
      String eventExplorerCta,
      String openSourceIdentityTitle,
      String openSourceIdentityDesc,
      String openSourceIdentityCta) {}

  @Inject EventService eventService;
  @Inject UserScheduleService userSchedule;
  @Inject UserProfileService userProfiles;
  @Inject CommunityBoardService boardService;
  @Inject UsageMetricsService metrics;
  @Inject SecurityIdentity identity;
  @Inject QuestService questService;
  @Inject GamificationService gamificationService;
  @Inject CfpSubmissionService cfpSubmissionService;
  @Inject CfpEventConfigService cfpEventConfigService;
  @Inject VolunteerApplicationService volunteerApplicationService;
  @Inject com.scanales.homedir.service.SpeakerService speakerService;

  @ConfigProperty(name = "homedir.data.dir", defaultValue = "data")
  String dataDirPath;

  @Inject VolunteerEventConfigService volunteerEventConfigService;
  @Inject ChallengeService challengeService;
  @Inject ProfileReadinessService profileReadinessService;

  @GET
  @Authenticated
  @Produces(MediaType.TEXT_HTML)
  public TemplateInstance profile(
      @jakarta.ws.rs.QueryParam("githubLinked") boolean githubLinked,
      @jakarta.ws.rs.QueryParam("discordLinked") boolean discordLinked,
      @jakarta.ws.rs.QueryParam("discordUnlinked") boolean discordUnlinked,
      @jakarta.ws.rs.QueryParam("githubError") String githubError,
      @jakarta.ws.rs.QueryParam("discordError") String discordError,
      @jakarta.ws.rs.QueryParam("speakerSaved") boolean speakerSaved,
      @jakarta.ws.rs.QueryParam("speakerError") String speakerError,
      @jakarta.ws.rs.QueryParam("photoSaved") String photoSaved,
      @jakarta.ws.rs.QueryParam("photoError") String photoError,
      @jakarta.ws.rs.QueryParam("linkGithub") boolean linkGithub,
      @jakarta.ws.rs.QueryParam("historyLimit") Integer historyLimitParam,
      @jakarta.ws.rs.CookieParam("QP_LOCALE") String localeCookie,
      @Context HttpHeaders headers,
      @Context io.vertx.ext.web.RoutingContext context) {
    metrics.recordPageView("/private/profile", headers, context);
    String email = getEmail();
    String name = getClaim("name");
    if (name == null || name.isBlank()) {
      name = email;
    }
    if (name == null || name.isBlank()) {
      name = "User";
    }
    String givenName = getClaim("given_name");
    String familyName = getClaim("family_name");
    String picture = getClaim("picture");
    String sub = getClaim("sub");
    if (sub == null || sub.isBlank()) {
      sub = email;
    }
    if (sub == null || sub.isBlank()) {
      sub = "anonymous";
    }

    final String finalLang = resolveLanguage(localeCookie, email, headers);
    AppMessages localizedMessages = resolveBundle(finalLang);
    ChallengeCopy challengeCopy = challengeCopy(finalLang);

    var groups = getEventGroupsForUser(email);
    var info = userSchedule.getTalkDetailsForUser(email);
    var summary = userSchedule.getSummaryForUser(email);
    var userProfile = userProfiles.upsert(email, name, email);
    var speakerProfile = userProfile.getSpeakerProfile();
    boolean speakerActive = speakerProfile != null && speakerProfile.active();
    com.scanales.homedir.model.Speaker speaker = speakerService.getSpeaker(email);
    String avatarUrl =
        firstNonBlank(
            picture,
            userProfile.getGithub() != null ? userProfile.getGithub().avatarUrl() : null,
            userProfile.getDiscord() != null ? userProfile.getDiscord().avatarUrl() : null);
    ProfileReadinessService.Readiness selectionReadiness =
        profileReadinessService.evaluate(userProfile, name, avatarUrl);
    gamificationService.award(email, GamificationActivity.PROFILE_VIEW);

    // Fetch Gamification Profile
    int resumeHistoryLimit =
        PaginationGuardrails.clampWindowStep(
            historyLimitParam, RESUME_HISTORY_STEP, RESUME_HISTORY_STEP, RESUME_HISTORY_MAX_WINDOW);
    QuestProfile questProfile = questService.getProfile(email, resumeHistoryLimit);
    int totalHistoryEntries =
        userProfile.getHistory() == null ? 0 : userProfile.getHistory().size();
    boolean resumeHistoryHasMore = totalHistoryEntries > questProfile.history.size();
    boolean resumeHistoryAtLimit =
        resumeHistoryHasMore && resumeHistoryLimit >= RESUME_HISTORY_MAX_WINDOW;
    int resumeHistoryNextLimit =
        PaginationGuardrails.nextWindow(
            resumeHistoryLimit, RESUME_HISTORY_STEP, RESUME_HISTORY_MAX_WINDOW);
    java.util.List<ClassProgress> classProgress =
        buildClassProgress(userProfile, questProfile.currentXp);
    DominantClassSummary dominantClassSummary =
        resolveDominantClassSummary(classProgress, localizedMessages);
    QuestClass dominantClass = dominantClassSummary.questClass();
    String dominantClassMessage = dominantClassSummary.message();
    java.util.List<ActivityClassMapping> activityClassMap =
        buildActivityClassMap(localizedMessages);
    java.util.Set<String> cfpUserIds = currentUserIds(email, sub);
    CfpSubmissionService.MineStats cfpOverviewStats =
        cfpSubmissionService.visibleStatsMineAcrossEvents(cfpUserIds);
    CfpSubmissionService.MineStats cfpInternalStats =
        cfpSubmissionService.statsMineAcrossEvents(cfpUserIds);
    int internalAccepted =
        cfpInternalStats.countsByStatus().getOrDefault(CfpSubmissionStatus.ACCEPTED, 0);
    CfpOverview cfpOverview =
        new CfpOverview(
            cfpOverviewStats.total(),
            internalAccepted,
            cfpOverviewStats.countsByStatus().getOrDefault(CfpSubmissionStatus.UNDER_REVIEW, 0),
            cfpOverviewStats.countsByStatus().getOrDefault(CfpSubmissionStatus.PENDING, 0),
            cfpOverviewStats.countsByStatus().getOrDefault(CfpSubmissionStatus.REJECTED, 0),
            cfpOverviewStats.countsByStatus().getOrDefault(CfpSubmissionStatus.WITHDRAWN, 0),
            cfpOverviewStats.distinctEvents());
    java.util.List<CfpSubmissionItem> cfpRecentSubmissions =
        cfpSubmissionService
            .listMineAcrossEvents(cfpUserIds, CfpSubmissionService.SortOrder.UPDATED_DESC, 10, 0)
            .stream()
            .map(this::toCfpSubmissionItem)
            .toList();
    CfpTimelineView cfpTimeline = resolveProfileCfpTimeline(cfpRecentSubmissions, finalLang);

    VolunteerApplicationService.MineStats volunteerMineStats =
        volunteerApplicationService.statsMineAcrossEvents(cfpUserIds);
    VolunteerOverview volunteerOverview =
        new VolunteerOverview(
            volunteerMineStats.total(),
            volunteerMineStats
                .countsByStatus()
                .getOrDefault(VolunteerApplicationStatus.SELECTED, 0),
            volunteerMineStats
                .countsByStatus()
                .getOrDefault(VolunteerApplicationStatus.UNDER_REVIEW, 0),
            volunteerMineStats.countsByStatus().getOrDefault(VolunteerApplicationStatus.APPLIED, 0),
            volunteerMineStats
                .countsByStatus()
                .getOrDefault(VolunteerApplicationStatus.NOT_SELECTED, 0),
            volunteerMineStats
                .countsByStatus()
                .getOrDefault(VolunteerApplicationStatus.WITHDRAWN, 0),
            volunteerMineStats.distinctEvents());
    java.util.List<VolunteerApplicationItem> volunteerRecentApplications =
        volunteerApplicationService
            .listMineAcrossEvents(
                cfpUserIds, VolunteerApplicationService.SortOrder.UPDATED_DESC, 10, 0)
            .stream()
            .map(this::toVolunteerApplicationItem)
            .toList();
    java.util.List<VolunteerEventItem> volunteerOpenEvents = listVolunteerOpenEvents();
    boolean selectionLocked =
        (cfpOverview.accepted() > 0 || volunteerOverview.selected() > 0)
            && !selectionReadiness.ready();
    java.util.List<ChallengeProfileCard> profileChallenges =
        challengeService.listProgressForUser(email).stream()
            .map(card -> toChallengeProfileCard(card, challengeCopy))
            .toList();
    int challengeCompleted =
        (int) profileChallenges.stream().filter(ChallengeProfileCard::completed).count();
    int challengeInProgress =
        (int)
            profileChallenges.stream()
                .filter(card -> !card.completed() && card.completedSteps() > 0)
                .count();
    ChallengeOverview challengeOverview =
        new ChallengeOverview(
            profileChallenges.size(),
            challengeCompleted,
            challengeInProgress,
            Math.max(0, profileChallenges.size() - challengeCompleted - challengeInProgress),
            profileChallenges.stream().mapToInt(ChallengeProfileCard::rewardHcoin).sum());

    int questProgressPercent = 0;
    if (questProfile.nextLevelXp > 0) {
      questProgressPercent =
          (int) Math.round((questProfile.currentXp * 100.0d) / (double) questProfile.nextLevelXp);
    }
    questProgressPercent = Math.max(0, Math.min(100, questProgressPercent));
    String publicProfileHandle =
        resolvePublicProfileHandle(
            email, userProfile.getGithub() != null ? userProfile.getGithub().login() : null);

    // Viral Feature: Social Tags
    String ogTitle = (name != null ? name : "Developer") + "'s Homedir";
    String questClass = (dominantClass != null) ? dominantClass.getDisplayName() : "Novice";
    int xp = questProfile.currentXp;
    String ogDescription =
        "Level "
            + (xp / 1000)
            + " "
            + questClass
            + ". Current XP: "
            + xp
            + ". Solving real engineering problems.";

    String userInitial =
        (name != null && !name.isEmpty()) ? name.substring(0, 1).toUpperCase() : "U";

    return Templates.profile(
            name,
            givenName,
            familyName,
            picture,
            email,
            sub,
            groups,
            info,
            summary.total(),
            summary.attended(),
            summary.rated(),
            userProfile.getGithub(),
            userProfile.getDiscord(),
            githubLinked,
            discordLinked,
            discordUnlinked,
            githubError,
            discordError,
            linkGithub,
            true,
            name,
            userInitial,
            classProgress,
            dominantClass,
            dominantClassMessage,
            activityClassMap,
            questProfile,
            resumeHistoryLimit,
            resumeHistoryNextLimit,
            resumeHistoryHasMore,
            resumeHistoryAtLimit,
            questProgressPercent,
            publicProfileHandle,
            cfpTimeline,
            finalLang,
            localizedMessages,
            ogTitle,
            ogDescription)
        .data("cfpOverview", cfpOverview)
        .data("cfpRecentSubmissions", cfpRecentSubmissions)
        .data("speakerProfile", speakerProfile)
        .data("speakerActive", speakerActive)
        .data("speakerSaved", speakerSaved)
        .data("speakerError", speakerError)
        .data("photoSaved", photoSaved)
        .data("photoError", photoError)
        .data(
            "speakerPhoto",
            speaker != null && speaker.getPhotoUrl() != null
                ? speaker.getPhotoUrl()
                : getClaim("picture"))
        .data(
            "hasCustomPhoto",
            speaker != null
                && speaker.getPhotoUrl() != null
                && speaker.getPhotoUrl().startsWith("/speaker/"))
        .data("selectionReadiness", selectionReadiness)
        .data("selectionLocked", selectionLocked)
        .data("volunteerOverview", volunteerOverview)
        .data("volunteerRecentApplications", volunteerRecentApplications)
        .data("volunteerOpenEvents", volunteerOpenEvents)
        .data("challengeOverview", challengeOverview)
        .data("profileChallenges", profileChallenges)
        .data("challengeCopy", challengeCopy)
        .data("speaker", speaker)
        .setAttribute("locale", java.util.Locale.forLanguageTag(finalLang));
  }

  @GET
  @Path("catalog")
  @Authenticated
  @Produces(MediaType.TEXT_HTML)
  public TemplateInstance catalog(@jakarta.ws.rs.CookieParam("QP_LOCALE") String localeCookie) {
    String email = getEmail();
    String name = getClaim("name");
    if (name == null || name.isBlank()) {
      name = email;
    }
    String finalLang = resolveLanguage(localeCookie, email, null);
    String initial = name.isBlank() ? "U" : name.substring(0, 1).toUpperCase(Locale.ROOT);
    AppMessages localizedMessages = resolveBundle(finalLang);
    return Templates.catalog(name, finalLang, localizedMessages)
        .data("userAuthenticated", true)
        .data("userName", name)
        .data("userInitial", initial)
        .setAttribute("locale", java.util.Locale.forLanguageTag(finalLang));
  }

  @GET
  @Path("add/{id}")
  @Authenticated
  public Response addTalkRedirect(
      @PathParam("id") String id,
      @Context HttpHeaders headers,
      @jakarta.ws.rs.QueryParam("visited") boolean visited,
      @jakarta.ws.rs.QueryParam("attended") boolean attended) {
    String email = getEmail();
    String name = getClaim("name");
    if (name == null) {
      name = email;
    }
    boolean added = userSchedule.addTalkForUser(email, id);
    if (added) {
      var talk = eventService.findTalk(id);
      metrics.recordTalkRegister(
          id,
          talk != null ? talk.getSpeakers() : java.util.List.of(),
          headers.getHeaderString("User-Agent"),
          name,
          email);
    }
    if (visited || attended) {
      userSchedule.updateTalk(email, id, true, null, null, null);
      return Response.seeOther(java.net.URI.create("/private/profile")).build();
    }
    return Response.status(Response.Status.SEE_OTHER).header("Location", "/talk/" + id).build();
  }

  @POST
  @Path("update/{id}")
  @Authenticated
  @Consumes(MediaType.APPLICATION_JSON)
  @Produces(MediaType.APPLICATION_JSON)
  public Response updateTalk(@PathParam("id") String id, @Valid UpdateRequest req) {
    String email = getEmail();
    UserScheduleService.TalkDetails previous = userSchedule.getTalkDetailsForUser(email).get(id);
    Integer previousRating = previous != null ? previous.rating : null;
    boolean ok =
        userSchedule.updateTalk(email, id, req.attended, req.rating, req.motivations, req.comment);
    if (ok && req.rating != null && previousRating == null) {
      gamificationService.award(email, GamificationActivity.SESSION_EVALUATION, id);
    }
    String status = ok ? "updated" : "missing";
    return Response.ok(java.util.Map.of("status", status)).build();
  }

  @RegisterForReflection
  public record UpdateRequest(
      Boolean attended,
      @Min(1) @Max(5) Integer rating,
      java.util.Set<String> motivations,
      @jakarta.validation.constraints.Size(max = 200) String comment) {}

  @POST
  @Path("add/{id}")
  @Authenticated
  @Produces({MediaType.APPLICATION_JSON, MediaType.TEXT_HTML})
  public Response addTalk(@PathParam("id") String id, @Context HttpHeaders headers) {
    String email = getEmail();
    String name = getClaim("name");
    if (name == null) {
      name = email;
    }
    boolean added = userSchedule.addTalkForUser(email, id);
    if (added) {
      var talk = eventService.findTalk(id);
      metrics.recordTalkRegister(
          id,
          talk != null ? talk.getSpeakers() : java.util.List.of(),
          headers.getHeaderString("User-Agent"),
          name,
          email);
    }
    String status = added ? "added" : "exists";
    if (acceptsJson(headers)) {
      var info = eventService.findTalkInfo(id);
      java.util.Map<String, Object> body = new java.util.HashMap<>();
      body.put("status", status);
      body.put("talkId", id);
      if (info != null) {
        body.put("eventId", info.event().getId());
      }
      return Response.ok(body).type(MediaType.APPLICATION_JSON).build();
    }
    return Response.status(Response.Status.SEE_OTHER).header("Location", "/talk/" + id).build();
  }

  @GET
  @Path("remove/{id}")
  @Authenticated
  public Response removeTalkRedirect(@PathParam("id") String id) {
    String email = getEmail();
    boolean removed = userSchedule.removeTalkForUser(email, id);
    if (removed) {
      metrics.recordTalkUnregister(id, email);
    }
    return Response.status(Response.Status.SEE_OTHER)
        .header("Location", "/private/profile")
        .build();
  }

  @POST
  @Path("remove/{id}")
  @Authenticated
  @Produces({MediaType.APPLICATION_JSON, MediaType.TEXT_HTML})
  public Response removeTalk(@PathParam("id") String id, @Context HttpHeaders headers) {
    String email = getEmail();
    boolean removed = userSchedule.removeTalkForUser(email, id);
    if (removed) {
      metrics.recordTalkUnregister(id, email);
    }
    String status = removed ? "removed" : "missing";
    if (acceptsJson(headers)) {
      return Response.ok(java.util.Map.of("status", status, "talkId", id))
          .type(MediaType.APPLICATION_JSON)
          .build();
    }
    return Response.status(Response.Status.SEE_OTHER)
        .header("Location", "/private/profile")
        .build();
  }

  @POST
  @Path("speaker")
  @Authenticated
  @Consumes(MediaType.APPLICATION_FORM_URLENCODED)
  public Response updateSpeakerProfile(
      @jakarta.ws.rs.FormParam("name") String name,
      @jakarta.ws.rs.FormParam("headline") String headline,
      @jakarta.ws.rs.FormParam("bio") String bio,
      @jakarta.ws.rs.FormParam("organization") String organization,
      @jakarta.ws.rs.FormParam("website") String website,
      @jakarta.ws.rs.FormParam("linkedin") String linkedin,
      @jakarta.ws.rs.FormParam("topics") String topics) {
    String email = getEmail();
    String target = "/private/profile#speaker-panel";
    var profile = userProfiles.upsert(email, getClaim("name"), email);
    if (!profile.hasActiveSpeakerProfile()) {
      return redirectWithStatus(target, "speakerError", "inactive");
    }
    if (name != null && !name.isBlank()) {
      userProfiles.mutate(
          email,
          stored -> {
            stored.setName(name);
            return true;
          });

      com.scanales.homedir.model.Speaker sp = speakerService.getSpeaker(email);
      if (sp == null) {
        sp = new com.scanales.homedir.model.Speaker(email, name);
      } else {
        sp.setName(name);
      }
      speakerService.saveSpeaker(sp);
    }
    java.util.List<String> topicList =
        topics == null
            ? java.util.List.of()
            : java.util.Arrays.stream(topics.split(","))
                .map(String::trim)
                .filter(item -> !item.isBlank())
                .toList();
    userProfiles.updateSpeakerProfile(
        email, headline, bio, organization, website, linkedin, topicList);
    return redirectWithStatus(target, "speakerSaved", "1");
  }

  @POST
  @Path("speaker/photo")
  @Authenticated
  @Consumes(MediaType.MULTIPART_FORM_DATA)
  public Response uploadSpeakerPhoto(@jakarta.ws.rs.FormParam("file") FileUpload file) {
    String email = getEmail();
    String target = "/private/profile#speaker-panel";
    var profile = userProfiles.upsert(email, getClaim("name"), email);
    if (!profile.hasActiveSpeakerProfile()) {
      return redirectWithStatus(target, "speakerError", "inactive");
    }
    if (file == null || file.fileName() == null || file.fileName().isBlank()) {
      return redirectWithStatus(target, "photoError", "missing_file");
    }
    String contentType = file.contentType();
    if (contentType == null
        || (!contentType.equals("image/png")
            && !contentType.equals("image/jpeg")
            && !contentType.equals("image/jpg"))) {
      String lowerName = file.fileName().toLowerCase();
      if (!lowerName.endsWith(".png")
          && !lowerName.endsWith(".jpg")
          && !lowerName.endsWith(".jpeg")) {
        return redirectWithStatus(target, "photoError", "invalid_type");
      }
    }
    long size = 0;
    try {
      size = java.nio.file.Files.size(file.uploadedFile());
    } catch (java.io.IOException e) {
      return redirectWithStatus(target, "photoError", "read_error");
    }
    if (size > 20 * 1024 * 1024) {
      return redirectWithStatus(target, "photoError", "too_large");
    }
    String safeSpeakerId = email.replaceAll("[^a-zA-Z0-9_.-]", "_");
    String extension = file.fileName().toLowerCase().endsWith(".png") ? ".png" : ".jpg";
    String fileName = "avatar_" + safeSpeakerId + extension;
    try {
      java.nio.file.Path uploadsRoot =
          java.nio.file.Paths.get(dataDirPath).resolve("uploads").resolve("speakers").normalize();
      java.nio.file.Files.createDirectories(uploadsRoot);
      String[] extensions = {".png", ".jpg", ".jpeg"};
      for (String ext : extensions) {
        try {
          java.nio.file.Files.deleteIfExists(uploadsRoot.resolve("avatar_" + safeSpeakerId + ext));
        } catch (java.io.IOException ignored) {
        }
      }
      java.nio.file.Path targetFile = uploadsRoot.resolve(fileName);
      java.nio.file.Files.copy(
          file.uploadedFile(), targetFile, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
      String photoUrl = "/speaker/" + email + "/photo";
      com.scanales.homedir.model.Speaker sp = speakerService.getSpeaker(email);
      if (sp == null) {
        sp = new com.scanales.homedir.model.Speaker(email, profile.getName());
      }
      sp.setPhotoUrl(photoUrl);
      speakerService.saveSpeaker(sp);
      return redirectWithStatus(target, "photoSaved", "1");
    } catch (java.io.IOException e) {
      return redirectWithStatus(target, "photoError", "save_error");
    }
  }

  @POST
  @Path("speaker/photo/reset")
  @Authenticated
  public Response resetSpeakerPhoto() {
    String email = getEmail();
    String target = "/private/profile#speaker-panel";
    var profile = userProfiles.upsert(email, getClaim("name"), email);
    if (!profile.hasActiveSpeakerProfile()) {
      return redirectWithStatus(target, "speakerError", "inactive");
    }
    String safeSpeakerId = email.replaceAll("[^a-zA-Z0-9_.-]", "_");
    java.nio.file.Path uploadsRoot =
        java.nio.file.Paths.get(dataDirPath).resolve("uploads").resolve("speakers").normalize();
    String[] extensions = {".png", ".jpg", ".jpeg"};
    for (String ext : extensions) {
      try {
        java.nio.file.Files.deleteIfExists(uploadsRoot.resolve("avatar_" + safeSpeakerId + ext));
      } catch (java.io.IOException ignored) {
      }
    }
    com.scanales.homedir.model.Speaker sp = speakerService.getSpeaker(email);
    if (sp != null) {
      sp.setPhotoUrl(getClaim("picture"));
      speakerService.saveSpeaker(sp);
    }
    return redirectWithStatus(target, "photoSaved", "1");
  }

  @POST
  @Path("speaker/talk")
  @Authenticated
  @Consumes(MediaType.APPLICATION_FORM_URLENCODED)
  public Response updateTalk(
      @FormParam("talkId") String talkId,
      @FormParam("title") String title,
      @FormParam("description") String description,
      @FormParam("durationMinutes") Integer duration,
      @FormParam("coSpeakers") String coSpeakersJson,
      @FormParam("redirect") String redirect) {

    String email = getEmail();
    if (email == null || email.isBlank()) {
      return Response.status(Response.Status.UNAUTHORIZED).build();
    }

    // Get user's speaker
    com.scanales.homedir.model.Speaker speaker = speakerService.getSpeaker(email);
    if (speaker == null) {
      return Response.status(Response.Status.FORBIDDEN)
          .entity(Map.of("error", "no_speaker_profile"))
          .build();
    }

    // Find talk
    com.scanales.homedir.model.Talk talk =
        speaker.getTalks().stream().filter(t -> t.getId().equals(talkId)).findFirst().orElse(null);

    if (talk == null) {
      return Response.status(Response.Status.NOT_FOUND)
          .entity(Map.of("error", "talk_not_found"))
          .build();
    }

    // Update talk fields
    if (title != null && !title.isBlank()) {
      talk.setName(title.substring(0, Math.min(title.length(), 120)));
    }
    if (description != null) {
      talk.setDescription(description.substring(0, Math.min(description.length(), 2000)));
    }
    if (duration != null && duration > 0) {
      talk.setDurationMinutes(duration);
    }

    // Update co-speakers if provided
    if (coSpeakersJson != null && !coSpeakersJson.isBlank()) {
      try {
        java.util.List<String> coSpeakerIds = parseCoSpeakers(coSpeakersJson);
        java.util.List<com.scanales.homedir.model.Speaker> existingSpeakers = talk.getSpeakers();
        java.util.List<com.scanales.homedir.model.Speaker> allSpeakers =
            new java.util.ArrayList<>();
        java.util.Set<String> seenIds = new java.util.HashSet<>();

        // Preserve original primary speaker
        com.scanales.homedir.model.Speaker primary =
            (existingSpeakers != null && !existingSpeakers.isEmpty())
                ? existingSpeakers.get(0)
                : speaker;
        allSpeakers.add(primary);
        seenIds.add(primary.getId());

        // Add current speaker if not already the primary
        if (!seenIds.contains(speaker.getId())) {
          allSpeakers.add(speaker);
          seenIds.add(speaker.getId());
        }

        // Add co-speakers from form, avoiding duplicates
        for (String csId : coSpeakerIds) {
          if (!seenIds.contains(csId)) {
            com.scanales.homedir.model.Speaker cs = speakerService.getSpeaker(csId);
            if (cs != null) {
              seenIds.add(csId);
              allSpeakers.add(cs);
            }
          }
        }
        talk.setSpeakers(allSpeakers);
      } catch (Exception e) {
        // Invalid JSON, skip co-speakers update
      }
    }

    // Save via SpeakerService (propagates to all speakers + events)
    speakerService.saveTalk(speaker.getId(), talk);

    String target =
        redirect != null && !redirect.isBlank() ? redirect : "/private/profile#speaker-panel";
    return redirectWithStatus(target, "talkSaved", "1");
  }

  @GET
  @Path("speaker/search")
  @Authenticated
  @Produces(MediaType.APPLICATION_JSON)
  public Response searchSpeakers(@QueryParam("q") String query) {
    if (query == null || query.length() < 2) {
      return Response.ok(java.util.List.of()).build();
    }

    java.util.List<com.scanales.homedir.model.Speaker> all = speakerService.listSpeakers();
    java.util.List<java.util.Map<String, String>> results =
        all.stream()
            .filter(
                s -> s.getName() != null && s.getName().toLowerCase().contains(query.toLowerCase()))
            .limit(10)
            .map(
                s ->
                    java.util.Map.of(
                        "id", s.getId(),
                        "name", s.getName(),
                        "bio", s.getBio() != null ? s.getBio() : ""))
            .toList();

    return Response.ok(results).build();
  }

  private java.util.List<String> parseCoSpeakers(String json) {
    try {
      com.fasterxml.jackson.databind.ObjectMapper mapper =
          new com.fasterxml.jackson.databind.ObjectMapper();
      return mapper.readValue(
          json, new com.fasterxml.jackson.core.type.TypeReference<java.util.List<String>>() {});
    } catch (Exception e) {
      return java.util.List.of();
    }
  }

  @POST
  @Path("update-class")
  @Authenticated
  @Consumes(MediaType.APPLICATION_FORM_URLENCODED)
  public Response updateClass(
      @jakarta.ws.rs.FormParam("questClass") String questClass,
      @jakarta.ws.rs.FormParam("redirect") String redirect) {
    String userId = getEmail();
    com.scanales.homedir.model.QuestClass qc =
        com.scanales.homedir.model.QuestClass.fromValue(questClass);
    userProfiles.updateQuestClass(userId, qc);

    if (redirect != null && !redirect.isBlank()) {
      return Response.seeOther(java.net.URI.create(redirect)).build();
    }
    return Response.seeOther(java.net.URI.create("/private/profile")).build();
  }

  @POST
  @Path("update-locale")
  @Authenticated
  @Consumes(MediaType.APPLICATION_FORM_URLENCODED)
  public Response updateLocale(
      @jakarta.ws.rs.FormParam("locale") String locale,
      @jakarta.ws.rs.FormParam("redirect") String redirect) {
    String userId = getEmail();

    // Validate locale simple check
    if (locale == null || (!locale.equals("en") && !locale.equals("es"))) {
      locale = "es"; // Default fallback
    }

    // 1. Update user profile preference
    userProfiles.updateLocale(userId, locale);

    // 2. Set Cookie
    jakarta.ws.rs.core.NewCookie localeCookie =
        new jakarta.ws.rs.core.NewCookie.Builder("QP_LOCALE")
            .value(locale)
            .path("/")
            .maxAge(60 * 60 * 24 * 365) // 1 year
            .build();

    String target = RedirectSanitizer.sanitizeInternalRedirect(redirect, "/private/profile");
    return Response.seeOther(java.net.URI.create(target)).cookie(localeCookie).build();
  }

  @POST
  @Path("link-discord")
  @Authenticated
  @Consumes(MediaType.APPLICATION_FORM_URLENCODED)
  public Response linkDiscord(
      @jakarta.ws.rs.FormParam("discordId") String discordId,
      @jakarta.ws.rs.FormParam("redirect") String redirect) {
    String target = RedirectSanitizer.sanitizeInternalRedirect(redirect, "/private/profile");
    // Manual discordId claims are intentionally disabled.
    // Secure claim flow must happen through Discord OAuth.
    return redirectWithStatus(target, "discordError", "oauth_required");
  }

  @POST
  @Path("unlink-discord")
  @Authenticated
  @Consumes(MediaType.APPLICATION_FORM_URLENCODED)
  public Response unlinkDiscord(@jakarta.ws.rs.FormParam("redirect") String redirect) {
    String userId = getEmail();
    String target = RedirectSanitizer.sanitizeInternalRedirect(redirect, "/private/profile");
    userProfiles.unlinkDiscord(userId);
    boardService.requestRefresh("discord-unlink");
    return redirectWithStatus(target, "discordUnlinked", "1");
  }

  private Response redirectWithStatus(String target, String key, String value) {
    String separator = target.contains("?") ? "&" : "?";
    return Response.seeOther(URI.create(target + separator + key + "=" + value)).build();
  }

  private boolean acceptsJson(HttpHeaders headers) {
    String accept = headers.getHeaderString(HttpHeaders.ACCEPT);
    return accept != null && accept.toLowerCase().contains(MediaType.APPLICATION_JSON);
  }

  private static String firstNonBlank(String... values) {
    if (values == null) {
      return null;
    }
    for (String value : values) {
      if (value == null) {
        continue;
      }
      String trimmed = value.trim();
      if (!trimmed.isEmpty()) {
        return trimmed;
      }
    }
    return null;
  }

  private String getClaim(String claimName) {
    Object value = null;
    if (identity.getPrincipal() instanceof OidcJwtCallerPrincipal oidc) {
      value = oidc.getClaim(claimName);
    }
    if (value == null) {
      value = identity.getAttribute(claimName);
    }
    return Optional.ofNullable(value).map(Object::toString).orElse(null);
  }

  private String getEmail() {
    String email = getClaim("email");
    if (email == null) {
      email = identity.getPrincipal().getName();
    }
    return email;
  }

  private java.util.List<EventGroup> getEventGroupsForUser(String email) {
    java.util.Set<String> talkIds = userSchedule.getTalksForUser(email);
    java.util.Map<com.scanales.homedir.model.Event, java.util.List<com.scanales.homedir.model.Talk>>
        talksByEvent = new java.util.HashMap<>();

    for (String id : talkIds) {
      com.scanales.homedir.model.TalkInfo info = eventService.findTalkInfo(id);
      if (info != null) {
        talksByEvent
            .computeIfAbsent(info.event(), k -> new java.util.ArrayList<>())
            .add(info.talk());
      }
    }

    java.util.List<EventGroup> groups = new java.util.ArrayList<>();
    for (java.util.Map.Entry<
            com.scanales.homedir.model.Event, java.util.List<com.scanales.homedir.model.Talk>>
        entry : talksByEvent.entrySet()) {
      com.scanales.homedir.model.Event event = entry.getKey();
      java.util.List<com.scanales.homedir.model.Talk> talks = entry.getValue();

      // Group by day
      java.util.Map<Integer, java.util.List<com.scanales.homedir.model.Talk>> talksByDay =
          talks.stream()
              .collect(
                  java.util.stream.Collectors.groupingBy(com.scanales.homedir.model.Talk::getDay));

      java.util.List<DayGroup> dayGroups =
          talksByDay.entrySet().stream()
              .sorted(java.util.Map.Entry.comparingByKey())
              .map(
                  e -> {
                    e.getValue()
                        .sort(
                            java.util.Comparator.comparing(
                                com.scanales.homedir.model.Talk::getStartTime));
                    return new DayGroup(e.getKey(), e.getValue());
                  })
              .toList();

      java.util.List<com.scanales.homedir.model.Speaker> speakers =
          talks.stream().flatMap(t -> t.getSpeakers().stream()).distinct().toList();

      groups.add(new EventGroup(event, dayGroups, speakers));
    }
    return groups;
  }

  private java.util.List<ClassProgress> buildClassProgress(
      com.scanales.homedir.model.UserProfile userProfile, int fallbackXp) {
    EnumMap<QuestClass, Integer> xpMap = new EnumMap<>(QuestClass.class);
    if (userProfile != null && userProfile.getClassXp() != null) {
      xpMap.putAll(userProfile.getClassXp());
    }
    int total = xpMap.values().stream().mapToInt(v -> Math.max(0, v)).sum();
    if (total <= 0 && userProfile != null && fallbackXp > 0) {
      QuestClass legacyClass =
          userProfile.getQuestClass() != null ? userProfile.getQuestClass() : QuestClass.ENGINEER;
      xpMap.put(legacyClass, fallbackXp);
      total = fallbackXp;
    }
    final int totalXp = total;
    final QuestClass dominant = userProfile != null ? userProfile.getDominantQuestClass() : null;
    return java.util.Arrays.stream(QuestClass.values())
        .map(
            qc -> {
              int xp = Math.max(0, xpMap.getOrDefault(qc, 0));
              int percentage = totalXp <= 0 ? 0 : (int) Math.round((xp * 100.0d) / totalXp);
              return new ClassProgress(
                  qc.name(),
                  qc.getDisplayName(),
                  qc.getEmoji(),
                  qc.getDescription(),
                  xp,
                  questService.calculateLevel(xp),
                  percentage,
                  qc == dominant);
            })
        .toList();
  }

  private DominantClassSummary resolveDominantClassSummary(
      java.util.List<ClassProgress> classProgress, AppMessages i18n) {
    if (classProgress == null || classProgress.isEmpty()) {
      return new DominantClassSummary(null, null);
    }
    java.util.List<ClassProgress> sorted =
        classProgress.stream()
            .sorted(
                java.util.Comparator.comparingInt(ClassProgress::xp)
                    .reversed()
                    .thenComparing(ClassProgress::value))
            .toList();
    ClassProgress primary = sorted.get(0);
    if (primary.xp() <= 0) {
      return new DominantClassSummary(null, null);
    }
    QuestClass primaryClass = QuestClass.fromValue(primary.value());
    if (sorted.size() > 1) {
      ClassProgress secondary = sorted.get(1);
      if (secondary.xp() > 0) {
        int diffXp = Math.max(0, primary.xp() - secondary.xp());
        int diffPercent =
            primary.xp() <= 0 ? 100 : (int) Math.round((diffXp * 100.0d) / primary.xp());
        boolean hybrid =
            diffXp <= DOMINANT_HYBRID_MARGIN_XP || diffPercent <= DOMINANT_HYBRID_MARGIN_PERCENT;
        if (hybrid) {
          return new DominantClassSummary(
              primaryClass,
              i18n.profile_dominant_class_hybrid(primary.displayName(), secondary.displayName()));
        }
      }
    }
    return new DominantClassSummary(
        primaryClass, i18n.profile_dominant_class(primary.displayName()));
  }

  private java.util.List<ActivityClassMapping> buildActivityClassMap(AppMessages i18n) {
    return java.util.List.of(
        new ActivityClassMapping(
            i18n.profile_activity_category_curation(),
            i18n.profile_activity_examples_curation(),
            QuestClass.SCIENTIST.getDisplayName(),
            "/comunidad?view=featured"),
        new ActivityClassMapping(
            i18n.profile_activity_category_lta(),
            i18n.profile_activity_examples_lta(),
            i18n.profile_activity_class_lta(),
            "/comunidad/picks"),
        new ActivityClassMapping(
            i18n.profile_activity_category_members(),
            i18n.profile_activity_examples_members(),
            QuestClass.SCIENTIST.getDisplayName(),
            "/comunidad/board"),
        new ActivityClassMapping(
            i18n.profile_activity_category_events(),
            i18n.profile_activity_examples_events(),
            QuestClass.WARRIOR.getDisplayName(),
            "/eventos"),
        new ActivityClassMapping(
            i18n.profile_activity_category_project(),
            i18n.profile_activity_examples_project(),
            QuestClass.ENGINEER.getDisplayName(),
            "/proyectos"),
        new ActivityClassMapping(
            i18n.profile_activity_category_notifications(),
            i18n.profile_activity_examples_notifications(),
            QuestClass.WARRIOR.getDisplayName(),
            "/notifications/center"),
        new ActivityClassMapping(
            i18n.profile_activity_category_connect(),
            i18n.profile_activity_examples_connect(),
            QuestClass.MAGE.getDisplayName(),
            "/private/profile"));
  }

  private String resolvePublicProfileHandle(String userId, String githubLogin) {
    String github = normalizeId(githubLogin);
    if (github != null) {
      return github;
    }
    String seed = normalizeId(userId);
    if (seed == null) {
      return null;
    }
    return "hd-" + shortHash(seed, 16);
  }

  private AppMessages resolveBundle(String lang) {
    try {
      return MessageBundles.get(AppMessages.class, Localized.Literal.of(lang));
    } catch (IllegalStateException e) {
      return MessageBundles.get(AppMessages.class);
    }
  }

  private String resolveLanguage(
      String localeCookie, String userId, jakarta.ws.rs.core.HttpHeaders headers) {
    String lang = "en";
    java.util.Optional<com.scanales.homedir.model.UserProfile> p = userProfiles.find(userId);
    if (p.isPresent() && p.get().getPreferredLocale() != null) {
      lang = p.get().getPreferredLocale();
    } else if (localeCookie != null && !localeCookie.isBlank()) {
      lang = localeCookie;
    } else if (headers != null) {
      for (java.util.Locale locale : headers.getAcceptableLanguages()) {
        if (locale == null) continue;
        String normalized = locale.getLanguage();
        if (normalized != null && !normalized.isBlank()) {
          normalized = normalized.trim().toLowerCase(java.util.Locale.ROOT);
          if ("en".equals(normalized) || "es".equals(normalized)) {
            lang = normalized;
            break;
          }
        }
      }
    }
    return "en".equalsIgnoreCase(lang) ? "en" : "es";
  }

  private static String normalizeId(String raw) {
    if (raw == null) {
      return null;
    }
    String normalized = raw.trim().toLowerCase(Locale.ROOT);
    return normalized.isBlank() ? null : normalized;
  }

  private static String shortHash(String value, int maxLength) {
    try {
      MessageDigest digest = MessageDigest.getInstance("SHA-256");
      byte[] hashed = digest.digest(value.getBytes(StandardCharsets.UTF_8));
      StringBuilder hex = new StringBuilder(hashed.length * 2);
      for (byte b : hashed) {
        hex.append(String.format("%02x", b));
      }
      int end = Math.min(hex.length(), Math.max(6, maxLength));
      return hex.substring(0, end);
    } catch (Exception e) {
      return Integer.toHexString(value.hashCode());
    }
  }

  private CfpSubmissionItem toCfpSubmissionItem(CfpSubmission submission) {
    if (submission == null) {
      return new CfpSubmissionItem(
          "", "", "", "", CfpSubmissionStatus.PENDING.apiValue(), "", "", "", "", "/eventos");
    }
    String eventId = submission.eventId() != null ? submission.eventId() : "";
    com.scanales.homedir.model.Event event = eventService.getEvent(eventId);
    String eventTitle =
        event != null && event.getTitle() != null && !event.getTitle().isBlank()
            ? event.getTitle()
            : eventId;
    Instant updatedAt =
        submission.updatedAt() != null ? submission.updatedAt() : submission.createdAt();
    String updatedAtLabel = updatedAt != null ? updatedAt.toString() : "";
    String status = privateStatus(submission).apiValue();
    String deliveryStatus = privateDeliveryStatus(submission);
    return new CfpSubmissionItem(
        submission.id(),
        eventId,
        eventTitle,
        submission.title(),
        status,
        updatedAtLabel,
        submission.assignedBlock(),
        submission.assignedScenario(),
        deliveryStatus,
        "/event/" + eventId + "/cfp#my-proposals");
  }

  private CfpSubmissionStatus privateStatus(CfpSubmission submission) {
    return cfpSubmissionService.visibleStatus(submission);
  }

  private String privateDeliveryStatus(CfpSubmission submission) {
    if (submission == null) {
      return "unknown";
    }
    boolean hasAssignment =
        (submission.assignedBlock() != null && !submission.assignedBlock().isBlank())
            || (submission.assignedScenario() != null && !submission.assignedScenario().isBlank());
    boolean hasPresentation = submission.presentationAsset() != null;
    if (hasAssignment && hasPresentation) {
      return "ready";
    }
    if (hasAssignment) {
      return "scheduled";
    }
    if (hasPresentation) {
      return "presentation_uploaded";
    }
    return privateStatus(submission) == CfpSubmissionStatus.ACCEPTED
        ? "accepted_pending_assignment"
        : "pending";
  }

  private CfpTimelineView resolveProfileCfpTimeline(
      java.util.List<CfpSubmissionItem> submissions, String language) {
    if (submissions == null || submissions.isEmpty()) {
      return null;
    }
    LinkedHashSet<String> eventIds = new LinkedHashSet<>();
    submissions.stream()
        .map(CfpSubmissionItem::eventId)
        .filter(id -> id != null && !id.isBlank())
        .forEach(eventIds::add);
    if (eventIds.isEmpty()) {
      return null;
    }
    LocalDate today = LocalDate.now(ZoneId.of("America/Santiago"));
    com.scanales.homedir.model.Event selectedEvent = null;
    String selectedEventId = null;
    long bestScore = Long.MAX_VALUE;
    for (String eventId : eventIds) {
      com.scanales.homedir.model.Event event = eventService.getEvent(eventId);
      if (event == null || event.getDate() == null) {
        continue;
      }
      long delta = ChronoUnit.DAYS.between(today, event.getDate());
      long score = delta >= 0 ? delta : (1_000_000L + Math.abs(delta));
      if (score < bestScore) {
        bestScore = score;
        selectedEvent = event;
        selectedEventId = eventId;
      }
    }
    if (selectedEvent == null || selectedEventId == null) {
      return null;
    }
    try {
      CfpEventConfigService.ResolvedEventConfig resolved =
          cfpEventConfigService.resolveForEvent(selectedEventId);
      Locale locale = Locale.forLanguageTag("en".equalsIgnoreCase(language) ? "en" : "es");
      return CfpTimelinePlanner.build(
              selectedEvent, resolved.opensAt(), resolved.closesAt(), locale)
          .orElse(null);
    } catch (Exception e) {
      // Log the error for debugging speaker profile 500 errors
      Log.warn(
          "Failed to resolve CFP timeline for eventId=" + selectedEventId + ": " + e.getMessage(),
          e);
      return null;
    }
  }

  private VolunteerApplicationItem toVolunteerApplicationItem(VolunteerApplication application) {
    if (application == null) {
      return new VolunteerApplicationItem(
          "", "", "", VolunteerApplicationStatus.APPLIED.apiValue(), "", "/eventos", null);
    }
    String eventId = application.eventId() != null ? application.eventId() : "";
    com.scanales.homedir.model.Event event = eventService.getEvent(eventId);
    String eventTitle =
        event != null && event.getTitle() != null && !event.getTitle().isBlank()
            ? event.getTitle()
            : eventId;
    Instant updatedAt =
        application.updatedAt() != null ? application.updatedAt() : application.createdAt();
    String updatedAtLabel = updatedAt != null ? updatedAt.toString() : "";
    String status =
        application.status() != null
            ? application.status().apiValue()
            : VolunteerApplicationStatus.APPLIED.apiValue();
    String manageUrl = "/event/" + eventId + "/volunteers";
    String loungeUrl =
        application.status() == VolunteerApplicationStatus.SELECTED
            ? "/event/" + eventId + "/volunteers#volunteer-lounge"
            : null;
    return new VolunteerApplicationItem(
        application.id(), eventId, eventTitle, status, updatedAtLabel, manageUrl, loungeUrl);
  }

  private java.util.List<VolunteerEventItem> listVolunteerOpenEvents() {
    LocalDate today = LocalDate.now(ZoneId.of("America/Santiago"));
    return eventService.listEvents().stream()
        .filter(event -> event != null && event.getId() != null && !event.getId().isBlank())
        .filter(event -> event.getDate() == null || !event.getDate().isBefore(today.minusDays(1)))
        .filter(
            event -> {
              try {
                return volunteerEventConfigService.resolveForEvent(event.getId()).currentlyOpen();
              } catch (Exception e) {
                return false;
              }
            })
        .sorted(
            Comparator.comparing(
                com.scanales.homedir.model.Event::getDate,
                Comparator.nullsLast(Comparator.naturalOrder())))
        .limit(6)
        .map(
            event ->
                new VolunteerEventItem(
                    event.getId(),
                    event.getTitle() != null ? event.getTitle() : event.getId(),
                    "/event/" + event.getId() + "/volunteers"))
        .toList();
  }

  private ChallengeProfileCard toChallengeProfileCard(
      ChallengeService.ChallengeProgressCard card, ChallengeCopy copy) {
    int totalSteps = Math.max(0, card.totalSteps());
    int completedSteps = Math.max(0, Math.min(card.completedSteps(), totalSteps));
    int progressPercent =
        totalSteps <= 0 ? 0 : (int) Math.round((completedSteps * 100.0d) / (double) totalSteps);
    String state = card.completed() ? "completed" : completedSteps > 0 ? "in_progress" : "ready";
    String statusLabel =
        switch (state) {
          case "completed" -> copy.statusCompleted();
          case "in_progress" -> copy.statusInProgress();
          default -> copy.statusReady();
        };
    return new ChallengeProfileCard(
        card.id(),
        Math.max(0, card.rewardHcoin()),
        completedSteps,
        totalSteps,
        Math.max(0, Math.min(100, progressPercent)),
        state,
        challengeActionUrl(card.id()),
        card.completed(),
        challengeTitle(card.id(), copy),
        challengeDescription(card.id(), copy),
        challengeCta(card.id(), copy),
        statusLabel,
        formatNamed(copy.rewardHcoinPattern(), "reward", Math.max(0, card.rewardHcoin())),
        formatNamed(copy.progressStepsPattern(), "completed", completedSteps, "total", totalSteps));
  }

  private ChallengeCopy challengeCopy(String language) {
    ResourceBundle bundle = localizedChallengeBundle(language);
    return new ChallengeCopy(
        bundleText(bundle, "profile_challenges_eyebrow"),
        bundleText(bundle, "profile_challenges_title"),
        bundleText(bundle, "profile_challenges_intro"),
        bundleText(bundle, "profile_challenges_home_cta"),
        bundleText(bundle, "profile_challenges_total"),
        bundleText(bundle, "profile_challenges_completed"),
        bundleText(bundle, "profile_challenges_in_progress"),
        bundleText(bundle, "profile_challenges_ready"),
        bundleText(bundle, "profile_challenges_rewards"),
        bundleText(bundle, "profile_challenges_progress_label"),
        bundleText(bundle, "profile_challenges_progress_percent"),
        bundleText(bundle, "challenge_status_completed"),
        bundleText(bundle, "challenge_status_in_progress"),
        bundleText(bundle, "challenge_status_ready"),
        bundleText(bundle, "challenge_reward_hcoin"),
        bundleText(bundle, "challenge_progress_steps"),
        bundleText(bundle, "challenge_community_scout_title"),
        bundleText(bundle, "challenge_community_scout_desc"),
        bundleText(bundle, "challenge_community_scout_cta"),
        bundleText(bundle, "challenge_event_explorer_title"),
        bundleText(bundle, "challenge_event_explorer_desc"),
        bundleText(bundle, "challenge_event_explorer_cta"),
        bundleText(bundle, "challenge_open_source_identity_title"),
        bundleText(bundle, "challenge_open_source_identity_desc"),
        bundleText(bundle, "challenge_open_source_identity_cta"));
  }

  private String bundleText(ResourceBundle bundle, String key) {
    return bundle.containsKey(key) ? bundle.getString(key) : key;
  }

  private ResourceBundle localizedChallengeBundle(String language) {
    Locale bundleLocale =
        "es".equalsIgnoreCase(language) ? Locale.forLanguageTag("es") : Locale.ROOT;
    return ResourceBundle.getBundle("messages/i18n", bundleLocale);
  }

  private String formatNamed(String pattern, Object... keyValues) {
    String formatted = pattern;
    for (int i = 0; i + 1 < keyValues.length; i += 2) {
      String key = String.valueOf(keyValues[i]);
      String value = String.valueOf(keyValues[i + 1]);
      formatted = formatted.replace("{" + key + "}", value);
    }
    return formatted;
  }

  private String challengeTitle(String challengeId, ChallengeCopy copy) {
    return switch (challengeId) {
      case "community-scout" -> copy.communityScoutTitle();
      case "event-explorer" -> copy.eventExplorerTitle();
      case "open-source-identity" -> copy.openSourceIdentityTitle();
      default -> challengeId;
    };
  }

  private String challengeDescription(String challengeId, ChallengeCopy copy) {
    return switch (challengeId) {
      case "community-scout" -> copy.communityScoutDesc();
      case "event-explorer" -> copy.eventExplorerDesc();
      case "open-source-identity" -> copy.openSourceIdentityDesc();
      default -> challengeId;
    };
  }

  private String challengeCta(String challengeId, ChallengeCopy copy) {
    return switch (challengeId) {
      case "community-scout" -> copy.communityScoutCta();
      case "event-explorer" -> copy.eventExplorerCta();
      case "open-source-identity" -> copy.openSourceIdentityCta();
      default -> copy.homeCta();
    };
  }

  private String challengeActionUrl(String challengeId) {
    if (challengeId == null || challengeId.isBlank()) {
      return "/private/profile#challenges-panel";
    }
    return switch (challengeId) {
      case "community-scout" -> "/comunidad/picks";
      case "event-explorer" -> "/eventos";
      case "open-source-identity" -> "/private/profile#integrations-panel";
      default -> "/private/profile#challenges-panel";
    };
  }

  private java.util.Set<String> currentUserIds(String email, String sub) {
    java.util.LinkedHashSet<String> ids = new java.util.LinkedHashSet<>();
    addNormalizedUserId(ids, email);
    addNormalizedUserId(ids, getClaim("email"));
    addNormalizedUserId(ids, sub);
    addNormalizedUserId(ids, getClaim("sub"));
    String principal =
        identity != null && identity.getPrincipal() != null
            ? identity.getPrincipal().getName()
            : null;
    addNormalizedUserId(ids, principal);
    return ids.isEmpty() ? java.util.Set.of() : java.util.Collections.unmodifiableSet(ids);
  }

  private static void addNormalizedUserId(java.util.Set<String> ids, String raw) {
    if (ids == null || raw == null) {
      return;
    }
    String normalized = raw.trim().toLowerCase(Locale.ROOT);
    if (!normalized.isBlank()) {
      ids.add(normalized);
    }
  }
}
