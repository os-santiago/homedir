package com.scanales.homedir.character.github;

import com.fasterxml.jackson.databind.JsonNode;
import com.scanales.homedir.character.Eligibility;
import com.scanales.homedir.character.EvidenceAttributes;
import com.scanales.homedir.character.EvidenceBatch;
import com.scanales.homedir.character.EvidenceItem;
import com.scanales.homedir.character.EvidenceKind;
import com.scanales.homedir.character.EvidenceSource;
import com.scanales.homedir.character.IneligibilityReason;
import com.scanales.homedir.character.SourceAccount;
import com.scanales.homedir.character.Verification;
import com.scanales.homedir.character.github.GithubSnapshot.GithubRepository;
import com.scanales.homedir.character.github.GithubSnapshot.GithubReviewThread;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Maps GitHub REST and Search API data to evidence and applies the eligibility rules of ruleset v1
 * section 1.1. Pure and offline: it never calls GitHub.
 *
 * <p>Records that are not evidence of the user's work (someone else's PR) or are not final yet (an
 * unmerged PR, an open issue, a pending review, a draft release) are skipped rather than recorded,
 * because the ledger is append-only and a recorded state could never change.
 */
public final class GithubEvidenceSource implements EvidenceSource<GithubSnapshot> {

  public static final String SOURCE_ID = "github";
  public static final String ISSUER = "api.github.com";

  /** Minimum review text for a {@code COMMENTED} review (ruleset 1.1). */
  static final int MIN_COMMENT_REVIEW_CHARS = 20;

  /** Stargazers that make a repository eligible for releases without external contributors. */
  static final int RELEASE_MIN_STARGAZERS = 5;

  /** At most one counted release per repository within this window (ruleset 1.1). */
  static final Duration RELEASE_WINDOW = Duration.ofDays(7);

  static final String PREFIX_PR = "pr:";
  static final String PREFIX_REVIEW = "review:";
  static final String PREFIX_ISSUE = "issue:";
  static final String PREFIX_RELEASE = "release:";
  static final String PREFIX_REPO = "repo:";

  @Override
  public String id() {
    return SOURCE_ID;
  }

  @Override
  public EvidenceBatch toEvidence(SourceAccount account, GithubSnapshot raw, Instant observedAt) {
    Objects.requireNonNull(account, "account");
    Objects.requireNonNull(raw, "raw");
    Objects.requireNonNull(observedAt, "observedAt");
    Mapping mapping = new Mapping(account, raw, observedAt);
    raw.pulls().forEach(mapping::pull);
    raw.reviewThreads().forEach(mapping::reviews);
    raw.issues().forEach(mapping::issue);
    raw.repositories().forEach(mapping::repository);
    return new EvidenceBatch(mapping.items, mapping.skipped);
  }

  /** State of one mapping run. */
  private static final class Mapping {
    private final SourceAccount account;
    private final Instant observedAt;
    private final Verification verification;
    private final Map<String, GithubRepository> repositories = new HashMap<>();
    private final List<EvidenceItem> items = new ArrayList<>();
    private final List<EvidenceBatch.Skipped> skipped = new ArrayList<>();

    Mapping(SourceAccount account, GithubSnapshot raw, Instant observedAt) {
      this.account = account;
      this.observedAt = observedAt;
      this.verification =
          new Verification(Verification.METHOD_OAUTH_LINKED_API, ISSUER, observedAt);
      for (GithubRepository repository : raw.repositories()) {
        String fullName = text(repository.repo(), "full_name");
        if (fullName != null) {
          repositories.putIfAbsent(fullName.toLowerCase(Locale.ROOT), repository);
        }
      }
    }

    // --- pr_merged -------------------------------------------------------------------------

    void pull(JsonNode pull) {
      String id = text(pull, "id");
      if (id == null) {
        skip(EvidenceKind.PR_MERGED, null, "missing-id");
        return;
      }
      String externalId = PREFIX_PR + id;
      JsonNode author = pull.path("user");
      if (!isAccount(author)) {
        skip(EvidenceKind.PR_MERGED, externalId, "not-authored-by-user");
        return;
      }
      Instant mergedAt = instant(pull, "merged_at");
      if (mergedAt == null) {
        skip(EvidenceKind.PR_MERGED, externalId, "not-merged");
        return;
      }
      JsonNode baseRepo = pull.path("base").path("repo");
      boolean ownRepo = isAccount(baseRepo.path("owner"));
      Integer size = size(pull);

      Eligibility eligibility;
      if (isBot(author)) {
        eligibility = Eligibility.ineligible(IneligibilityReason.BOT_AUTHOR);
      } else if (ownRepo && baseRepo.path("fork").asBoolean(false)) {
        eligibility = Eligibility.ineligible(IneligibilityReason.FORK_OWNED_BY_USER);
      } else if (ownRepo && isAccount(pull.path("merged_by"))) {
        eligibility = Eligibility.ineligible(IneligibilityReason.SELF_MERGED_OWN_REPO);
      } else if (size != null && size == 0) {
        eligibility = Eligibility.ineligible(IneligibilityReason.ZERO_LINE_CHANGE);
      } else {
        eligibility = Eligibility.ofEligible();
      }
      add(
          EvidenceKind.PR_MERGED,
          externalId,
          text(pull, "html_url"),
          text(baseRepo, "full_name"),
          null,
          mergedAt,
          attributes(baseRepo, size, null),
          eligibility);
    }

    private static Integer size(JsonNode pull) {
      JsonNode additions = pull.get("additions");
      JsonNode deletions = pull.get("deletions");
      if (additions == null
          || deletions == null
          || !additions.isNumber()
          || !deletions.isNumber()) {
        // The list endpoint omits line counts; an unknown size is not a zero-line change.
        return null;
      }
      return Math.max(0, additions.asInt()) + Math.max(0, deletions.asInt());
    }

    // --- review_submitted ------------------------------------------------------------------

    void reviews(GithubReviewThread thread) {
      JsonNode pull = thread.pull();
      String pullId = text(pull, "id");
      String parentExternalId = pullId == null ? null : PREFIX_PR + pullId;
      JsonNode baseRepo = pull.path("base").path("repo");
      boolean ownPull = isAccount(pull.path("user"));

      List<JsonNode> reviews = new ArrayList<>(thread.reviews());
      reviews.sort(
          Comparator.comparing(
                  (JsonNode r) -> instant(r, "submitted_at"),
                  Comparator.nullsLast(Comparator.naturalOrder()))
              .thenComparing(r -> r.path("id").asLong()));

      for (JsonNode review : reviews) {
        String id = text(review, "id");
        if (id == null || parentExternalId == null) {
          skip(EvidenceKind.REVIEW_SUBMITTED, id == null ? null : PREFIX_REVIEW + id, "missing-id");
          continue;
        }
        String externalId = PREFIX_REVIEW + id;
        JsonNode reviewer = review.path("user");
        if (!isAccount(reviewer)) {
          skip(EvidenceKind.REVIEW_SUBMITTED, externalId, "not-reviewed-by-user");
          continue;
        }
        String state = upper(text(review, "state"));
        Instant submittedAt = instant(review, "submitted_at");
        if ("PENDING".equals(state) || submittedAt == null) {
          skip(EvidenceKind.REVIEW_SUBMITTED, externalId, "pending-review");
          continue;
        }

        Eligibility eligibility;
        if (isBot(reviewer)) {
          eligibility = Eligibility.ineligible(IneligibilityReason.BOT_AUTHOR);
        } else if (ownPull) {
          eligibility = Eligibility.ineligible(IneligibilityReason.OWN_PR_REVIEW);
        } else if ("APPROVED".equals(state) || "CHANGES_REQUESTED".equals(state)) {
          eligibility = Eligibility.ofEligible();
        } else if ("COMMENTED".equals(state)) {
          String body = text(review, "body");
          int length = body == null ? 0 : body.strip().codePointCount(0, body.strip().length());
          eligibility =
              length >= MIN_COMMENT_REVIEW_CHARS
                  ? Eligibility.ofEligible()
                  : Eligibility.ineligible(IneligibilityReason.EMPTY_REVIEW);
        } else if ("DISMISSED".equals(state)) {
          eligibility = Eligibility.ineligible(IneligibilityReason.DISMISSED_REVIEW);
        } else {
          skip(EvidenceKind.REVIEW_SUBMITTED, externalId, "unknown-review-state");
          continue;
        }
        add(
            EvidenceKind.REVIEW_SUBMITTED,
            externalId,
            text(review, "html_url"),
            text(baseRepo, "full_name"),
            parentExternalId,
            submittedAt,
            attributes(baseRepo, null, null),
            eligibility);
      }
    }

    // --- issue_resolved --------------------------------------------------------------------

    void issue(JsonNode issue) {
      String id = text(issue, "id");
      if (id == null) {
        skip(EvidenceKind.ISSUE_RESOLVED, null, "missing-id");
        return;
      }
      String externalId = PREFIX_ISSUE + id;
      JsonNode pullRequest = issue.get("pull_request");
      if (pullRequest != null && !pullRequest.isNull()) {
        // The issues and search APIs also return PRs; those are handled as pr_merged.
        skip(EvidenceKind.ISSUE_RESOLVED, externalId, "pull-request");
        return;
      }
      JsonNode author = issue.path("user");
      if (!isAccount(author)) {
        skip(EvidenceKind.ISSUE_RESOLVED, externalId, "not-authored-by-user");
        return;
      }
      Instant closedAt = instant(issue, "closed_at");
      if (!"closed".equalsIgnoreCase(text(issue, "state")) || closedAt == null) {
        skip(EvidenceKind.ISSUE_RESOLVED, externalId, "not-closed");
        return;
      }

      String fullName = issueRepositoryFullName(issue);
      GithubRepository repository =
          fullName == null ? null : repositories.get(fullName.toLowerCase(Locale.ROOT));
      JsonNode repo = repository == null ? issue.path("repository") : repository.repo();
      boolean ownRepo;
      if (repo.path("owner").isObject()) {
        ownRepo = isAccount(repo.path("owner"));
      } else {
        String ownerLogin = fullName == null ? null : fullName.split("/", 2)[0];
        ownRepo = account.matches(ownerLogin, null);
      }

      String reason = lower(text(issue, "state_reason"));
      Eligibility eligibility;
      if (isBot(author)) {
        eligibility = Eligibility.ineligible(IneligibilityReason.BOT_AUTHOR);
      } else if (ownRepo) {
        eligibility = Eligibility.ineligible(IneligibilityReason.OWN_REPO_ISSUE);
      } else if ("not_planned".equals(reason)) {
        eligibility = Eligibility.ineligible(IneligibilityReason.NOT_PLANNED);
      } else if ("duplicate".equals(reason)) {
        eligibility = Eligibility.ineligible(IneligibilityReason.DUPLICATE_ISSUE);
      } else if (!"completed".equals(reason)) {
        eligibility = Eligibility.ineligible(IneligibilityReason.NOT_COMPLETED);
      } else {
        eligibility = Eligibility.ofEligible();
      }
      add(
          EvidenceKind.ISSUE_RESOLVED,
          externalId,
          text(issue, "html_url"),
          fullName,
          null,
          closedAt,
          attributes(repo, null, null),
          eligibility);
    }

    private static String issueRepositoryFullName(JsonNode issue) {
      String fromObject = text(issue.path("repository"), "full_name");
      if (fromObject != null) {
        return fromObject;
      }
      String url = text(issue, "repository_url");
      if (url == null) {
        return null;
      }
      int index = url.indexOf("/repos/");
      if (index < 0) {
        return null;
      }
      String path = url.substring(index + "/repos/".length());
      String[] parts = path.split("/");
      return parts.length >= 2 ? parts[0] + "/" + parts[1] : null;
    }

    // --- repo_maintained and release_published ---------------------------------------------

    void repository(GithubRepository repository) {
      JsonNode repo = repository.repo();
      int externalContributors = externalContributors(repository.mergedPullsSearch());
      maintained(repo, externalContributors);
      releases(repository, externalContributors);
    }

    private void maintained(JsonNode repo, int externalContributors) {
      String id = text(repo, "id");
      if (id == null) {
        skip(EvidenceKind.REPO_MAINTAINED, null, "missing-id");
        return;
      }
      String externalId = PREFIX_REPO + id;
      if (!isAccount(repo.path("owner"))) {
        skip(EvidenceKind.REPO_MAINTAINED, externalId, "not-owned-by-user");
        return;
      }
      Instant createdAt = instant(repo, "created_at");
      if (createdAt == null) {
        skip(EvidenceKind.REPO_MAINTAINED, externalId, "missing-timestamp");
        return;
      }
      Eligibility eligibility;
      if (repo.path("fork").asBoolean(false)) {
        eligibility = Eligibility.ineligible(IneligibilityReason.FORK_OWNED_BY_USER);
      } else if (externalContributors < 1) {
        eligibility = Eligibility.ineligible(IneligibilityReason.NO_EXTERNAL_CONTRIBUTORS);
      } else {
        eligibility = Eligibility.ofEligible();
      }
      add(
          EvidenceKind.REPO_MAINTAINED,
          externalId,
          text(repo, "html_url"),
          text(repo, "full_name"),
          null,
          createdAt,
          attributes(repo, null, Math.max(0, repo.path("stargazers_count").asInt(0))),
          eligibility);
    }

    private void releases(GithubRepository repository, int externalContributors) {
      JsonNode repo = repository.repo();
      boolean repoQualifies =
          externalContributors >= 1
              || repo.path("stargazers_count").asInt(0) >= RELEASE_MIN_STARGAZERS;
      List<JsonNode> releases = new ArrayList<>(repository.releases());
      releases.sort(
          Comparator.comparing(
                  (JsonNode r) -> instant(r, "published_at"),
                  Comparator.nullsLast(Comparator.naturalOrder()))
              .thenComparing(r -> r.path("id").asLong()));

      Instant lastCounted = null;
      for (JsonNode release : releases) {
        String id = text(release, "id");
        if (id == null) {
          skip(EvidenceKind.RELEASE_PUBLISHED, null, "missing-id");
          continue;
        }
        String externalId = PREFIX_RELEASE + id;
        if (release.path("draft").asBoolean(false)) {
          skip(EvidenceKind.RELEASE_PUBLISHED, externalId, "draft-release");
          continue;
        }
        Instant publishedAt = instant(release, "published_at");
        if (publishedAt == null) {
          skip(EvidenceKind.RELEASE_PUBLISHED, externalId, "not-published");
          continue;
        }
        JsonNode author = release.path("author");
        if (!isAccount(author)) {
          skip(EvidenceKind.RELEASE_PUBLISHED, externalId, "not-published-by-user");
          continue;
        }

        Eligibility eligibility;
        if (isBot(author)) {
          eligibility = Eligibility.ineligible(IneligibilityReason.BOT_AUTHOR);
        } else if (release.path("prerelease").asBoolean(false)) {
          eligibility = Eligibility.ineligible(IneligibilityReason.PRERELEASE);
        } else if (!repoQualifies) {
          eligibility = Eligibility.ineligible(IneligibilityReason.REPO_BELOW_RELEASE_THRESHOLD);
        } else if (lastCounted != null && publishedAt.isBefore(lastCounted.plus(RELEASE_WINDOW))) {
          eligibility = Eligibility.ineligible(IneligibilityReason.RELEASE_RATE_LIMITED);
        } else {
          eligibility = Eligibility.ofEligible();
          lastCounted = publishedAt;
        }
        add(
            EvidenceKind.RELEASE_PUBLISHED,
            externalId,
            text(release, "html_url"),
            text(repo, "full_name"),
            null,
            publishedAt,
            attributes(repo, null, null),
            eligibility);
      }
    }

    /**
     * Distinct accounts, other than the user and bots, with a merged PR in the repository (ruleset
     * 1.1, "external contributor").
     */
    private int externalContributors(JsonNode search) {
      if (search == null) {
        return 0;
      }
      Set<String> authors = new HashSet<>();
      for (JsonNode item : search.path("items")) {
        JsonNode pullRequest = item.path("pull_request");
        if (!pullRequest.isObject()) {
          continue;
        }
        JsonNode mergedAt = pullRequest.get("merged_at");
        if (mergedAt != null && mergedAt.isNull()) {
          continue;
        }
        JsonNode author = item.path("user");
        String login = text(author, "login");
        if (login == null || isBot(author) || isAccount(author)) {
          continue;
        }
        String key = text(author, "id");
        authors.add(key != null ? key : login.toLowerCase(Locale.ROOT));
      }
      return authors.size();
    }

    // --- helpers ---------------------------------------------------------------------------

    private EvidenceAttributes attributes(JsonNode repo, Integer size, Integer stargazers) {
      String language = text(repo, "language");
      List<String> topics = topics(repo);
      String fullName = text(repo, "full_name");
      GithubRepository known =
          fullName == null ? null : repositories.get(fullName.toLowerCase(Locale.ROOT));
      if (known != null) {
        // Embedded repository objects can be partial; the full repository object wins.
        if (language == null) {
          language = text(known.repo(), "language");
        }
        if (topics.isEmpty()) {
          topics = topics(known.repo());
        }
      }
      return new EvidenceAttributes(language, topics, size, stargazers);
    }

    private static List<String> topics(JsonNode repo) {
      List<String> topics = new ArrayList<>();
      for (JsonNode topic : repo.path("topics")) {
        if (topic.isTextual()) {
          topics.add(topic.asText());
        }
      }
      return topics;
    }

    private boolean isAccount(JsonNode user) {
      if (user == null || !user.isObject()) {
        return false;
      }
      return account.matches(text(user, "login"), text(user, "id"));
    }

    private static boolean isBot(JsonNode user) {
      String login = text(user, "login");
      return "Bot".equalsIgnoreCase(text(user, "type"))
          || (login != null && login.toLowerCase(Locale.ROOT).endsWith("[bot]"));
    }

    private void add(
        EvidenceKind kind,
        String externalId,
        String url,
        String subject,
        String parentExternalId,
        Instant occurredAt,
        EvidenceAttributes attributes,
        Eligibility eligibility) {
      items.add(
          EvidenceItem.create(
              account.userId(),
              SOURCE_ID,
              kind,
              externalId,
              url,
              subject,
              parentExternalId,
              occurredAt,
              observedAt,
              attributes,
              verification,
              eligibility));
    }

    private void skip(EvidenceKind kind, String externalId, String reason) {
      skipped.add(new EvidenceBatch.Skipped(kind, externalId, reason));
    }
  }

  static String text(JsonNode node, String field) {
    if (node == null) {
      return null;
    }
    JsonNode value = node.get(field);
    if (value == null || value.isNull() || value.isContainerNode()) {
      return null;
    }
    String text = value.asText();
    return text.isBlank() ? null : text;
  }

  static Instant instant(JsonNode node, String field) {
    String value = text(node, field);
    if (value == null) {
      return null;
    }
    try {
      return Instant.parse(value);
    } catch (DateTimeParseException e) {
      return null;
    }
  }

  private static String upper(String value) {
    return value == null ? null : value.toUpperCase(Locale.ROOT);
  }

  private static String lower(String value) {
    return value == null ? null : value.toLowerCase(Locale.ROOT);
  }
}
