package com.scanales.homedir.character.github;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.scanales.homedir.character.EvidenceBatch;
import com.scanales.homedir.character.EvidenceItem;
import com.scanales.homedir.character.EvidenceKind;
import com.scanales.homedir.character.SourceAccount;
import com.scanales.homedir.character.Verification;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

/** Ruleset v1 section 1.1 eligibility, one test per rule, from recorded GitHub fixtures. */
class GithubEvidenceSourceTest {

  private static final Instant OBSERVED = Instant.parse("2026-12-08T12:00:00Z");
  private static final GithubEvidenceSource SOURCE = new GithubEvidenceSource();
  private static EvidenceBatch batch;

  @BeforeAll
  static void mapFixtures() {
    batch = SOURCE.toEvidence(GithubFixtures.octocat(), GithubFixtures.snapshot(), OBSERVED);
  }

  @Test
  void sourceIdIsGithub() {
    assertEquals("github", SOURCE.id());
  }

  @Test
  void everyItemCarriesProvenance() {
    assertFalse(batch.items().isEmpty());
    for (EvidenceItem item : batch.items()) {
      assertEquals(GithubFixtures.USER_ID, item.userId());
      assertEquals("github", item.source());
      assertEquals(OBSERVED, item.observedAt());
      assertEquals(Verification.METHOD_OAUTH_LINKED_API, item.verification().method());
      assertEquals("api.github.com", item.verification().issuer());
      assertEquals(OBSERVED, item.verification().verifiedAt());
      assertTrue(item.url().startsWith("https://github.com/"), item.url());
      assertNotNull(item.subject());
      assertTrue(item.contentHash().startsWith("sha256:"));
    }
  }

  @Test
  void mappingIsDeterministic() {
    EvidenceBatch again =
        SOURCE.toEvidence(GithubFixtures.octocat(), GithubFixtures.snapshot(), OBSERVED);
    assertEquals(batch, again);
  }

  @Test
  void reobservingKeepsTheContentHash() {
    EvidenceBatch later =
        SOURCE.toEvidence(
            GithubFixtures.octocat(), GithubFixtures.snapshot(), OBSERVED.plusSeconds(86_400));
    for (int i = 0; i < batch.items().size(); i++) {
      assertEquals(batch.items().get(i).contentHash(), later.items().get(i).contentHash());
    }
  }

  @Nested
  class PrMerged {

    @Test
    void externalPrMergedByMaintainerIsEligibleWithSizeAndRepoFacts() {
      EvidenceItem item = eligible("pr:7101");
      assertEquals(EvidenceKind.PR_MERGED, item.kind());
      assertEquals("octo/lib", item.subject());
      assertEquals("https://github.com/octo/lib/pull/101", item.url());
      assertEquals(Instant.parse("2026-10-05T15:00:00Z"), item.occurredAt());
      assertEquals(120, item.attributes().size());
      assertEquals("Go", item.attributes().language());
      assertEquals(List.of("cli", "kubernetes"), item.attributes().topics());
      assertNull(item.attributes().stargazers());
    }

    @Test
    void ownRepoMergedBySomeoneElseIsEligible() {
      eligible("pr:7202");
    }

    @Test
    void selfMergedInOwnRepoIsIneligible() {
      ineligible("pr:7201", "self-merged-own-repo");
    }

    @Test
    void prInForkOwnedByUserIsIneligible() {
      ineligible("pr:7301", "fork-owned-by-user");
    }

    @Test
    void zeroLineChangeIsIneligible() {
      ineligible("pr:7102", "zero-line-change");
    }

    @Test
    void botAuthorIsIneligible() {
      SourceAccount bot = new SourceAccount("bot@example.com", "octo-release-bot[bot]", "7777");
      EvidenceBatch botBatch = SOURCE.toEvidence(bot, GithubFixtures.snapshot(), OBSERVED);
      EvidenceItem item = find(botBatch, "pr:7105").orElseThrow();
      assertEquals("bot-author", item.eligibility().reason());
    }

    @Test
    void unmergedPrIsNotRecorded() {
      assertSkipped("pr:7103", "not-merged");
    }

    @Test
    void someoneElsesPrIsNotRecorded() {
      assertSkipped("pr:7104", "not-authored-by-user");
    }

    @Test
    void unknownLineCountIsNotTreatedAsZero() {
      ObjectNode pull = GithubFixtures.read("pulls.json").get(1).deepCopy();
      pull.remove("additions");
      pull.remove("deletions");
      EvidenceBatch result =
          SOURCE.toEvidence(
              GithubFixtures.octocat(),
              new GithubSnapshot(List.of(), List.of(pull), List.of(), List.of()),
              OBSERVED);
      EvidenceItem item = result.items().get(0);
      assertTrue(item.eligibility().eligible());
      assertNull(item.attributes().size());
    }
  }

  @Nested
  class ReviewSubmitted {

    @Test
    void approvalOnSomeoneElsesPrIsEligibleAndLinkedToThePr() {
      EvidenceItem item = eligible("review:8001");
      assertEquals(EvidenceKind.REVIEW_SUBMITTED, item.kind());
      assertEquals("pr:7400", item.parentExternalId());
      assertEquals("octo/lib", item.subject());
    }

    @Test
    void changesRequestedIsEligible() {
      eligible("review:8002");
    }

    @Test
    void commentWithTwentyCharactersIsEligible() {
      eligible("review:8101");
    }

    @Test
    void commentBelowTwentyCharactersIsAnEmptyReview() {
      ineligible("review:8003", "empty-review");
      ineligible("review:8102", "empty-review");
    }

    @Test
    void reviewOnOwnPrIsIneligible() {
      ineligible("review:8201", "own-pr-review");
    }

    @Test
    void dismissedReviewIsIneligible() {
      ineligible("review:8006", "dismissed-review");
    }

    @Test
    void pendingAndOtherPeoplesReviewsAreNotRecorded() {
      assertSkipped("review:8004", "pending-review");
      assertSkipped("review:8005", "not-reviewed-by-user");
      assertSkipped("review:8202", "not-reviewed-by-user");
    }
  }

  @Nested
  class IssueResolved {

    @Test
    void completedIssueInSomeoneElsesRepoIsEligible() {
      EvidenceItem item = eligible("issue:9301");
      assertEquals(EvidenceKind.ISSUE_RESOLVED, item.kind());
      assertEquals("octo/lib", item.subject());
      assertEquals(Instant.parse("2026-10-02T10:00:00Z"), item.occurredAt());
      assertEquals("Go", item.attributes().language());
    }

    @Test
    void notPlannedIsIneligible() {
      ineligible("issue:9302", "not-planned");
    }

    @Test
    void duplicateIsIneligible() {
      ineligible("issue:9303", "duplicate");
    }

    @Test
    void issueInOwnRepoIsIneligible() {
      ineligible("issue:9304", "own-repo-issue");
    }

    @Test
    void closedWithoutCompletedReasonIsIneligible() {
      ineligible("issue:9307", "not-completed");
    }

    @Test
    void openIssuesPullRequestsAndOthersIssuesAreNotRecorded() {
      assertSkipped("issue:9305", "not-closed");
      assertSkipped("issue:9306", "pull-request");
      assertSkipped("issue:9308", "not-authored-by-user");
    }
  }

  @Nested
  class ReleasePublished {

    @Test
    void releaseInRepoWithExternalContributorsIsEligible() {
      EvidenceItem item = eligible("release:6001");
      assertEquals(EvidenceKind.RELEASE_PUBLISHED, item.kind());
      assertEquals("octocat/tool", item.subject());
      assertEquals("Java", item.attributes().language());
    }

    @Test
    void secondReleaseWithinSevenDaysIsRateLimited() {
      ineligible("release:6002", "release-rate-limited");
    }

    @Test
    void releaseExactlySevenDaysAfterTheCountedOneIsEligible() {
      eligible("release:6003");
    }

    @Test
    void preReleaseIsIneligible() {
      ineligible("release:6004", "prerelease");
    }

    @Test
    void releaseInRepoWithoutExternalContributorsOrFiveStarsIsIneligible() {
      ineligible("release:6101", "repo-below-release-threshold");
    }

    @Test
    void releaseInRepoWithFiveOrMoreStargazersIsEligible() {
      eligible("release:6201");
    }

    @Test
    void draftsAndOtherPeoplesReleasesAreNotRecorded() {
      assertSkipped("release:6005", "draft-release");
      assertSkipped("release:6006", "not-published-by-user");
    }
  }

  @Nested
  class RepoMaintained {

    @Test
    void ownRepoWithExternalContributorsIsEligibleWithStargazers() {
      EvidenceItem item = eligible("repo:5002");
      assertEquals(EvidenceKind.REPO_MAINTAINED, item.kind());
      assertEquals(63, item.attributes().stargazers());
      assertEquals(List.of("automation", "testing"), item.attributes().topics());
      assertNull(item.attributes().size());
    }

    @Test
    void forkIsIneligible() {
      ineligible("repo:5004", "fork-owned-by-user");
    }

    @Test
    void repoWithoutExternalContributorsIsIneligible() {
      // Its own PRs, a bot PR and an unmerged PR from someone else do not count.
      ineligible("repo:5003", "no-external-contributors");
      // Stargazers make releases eligible but not repo_maintained.
      ineligible("repo:5005", "no-external-contributors");
    }

    @Test
    void someoneElsesRepoIsNotRecorded() {
      assertSkipped("repo:5001", "not-owned-by-user");
    }
  }

  @Test
  void accountIsMatchedByStableIdEvenAfterARename() {
    SourceAccount renamed = new SourceAccount(GithubFixtures.USER_ID, "old-login", "583231");
    EvidenceBatch result = SOURCE.toEvidence(renamed, GithubFixtures.snapshot(), OBSERVED);
    assertEquals(batch.items().size(), result.items().size());
  }

  @Test
  void recordsWithoutIdsAreSkipped() {
    ObjectMapper mapper = new ObjectMapper();
    JsonNode empty = mapper.createObjectNode();
    EvidenceBatch result =
        SOURCE.toEvidence(
            GithubFixtures.octocat(),
            new GithubSnapshot(
                List.of(new GithubSnapshot.GithubRepository(empty, null, List.of(empty))),
                List.of(empty),
                List.of(new GithubSnapshot.GithubReviewThread(empty, List.of(empty))),
                List.of(empty)),
            OBSERVED);
    assertTrue(result.items().isEmpty());
    assertEquals(5, result.skipped().size());
    assertTrue(result.skipped().stream().allMatch(s -> "missing-id".equals(s.reason())));
  }

  private static EvidenceItem eligible(String externalId) {
    EvidenceItem item = find(batch, externalId).orElseThrow(() -> new AssertionError(externalId));
    assertTrue(item.eligibility().eligible(), externalId + " " + item.eligibility());
    return item;
  }

  private static void ineligible(String externalId, String reason) {
    EvidenceItem item = find(batch, externalId).orElseThrow(() -> new AssertionError(externalId));
    assertFalse(item.eligibility().eligible(), externalId);
    assertEquals(reason, item.eligibility().reason());
    assertEquals("ineligible:" + reason, item.eligibility().label());
  }

  private static void assertSkipped(String externalId, String reason) {
    assertTrue(find(batch, externalId).isEmpty(), externalId + " must not be recorded");
    assertTrue(
        batch.skipped().stream()
            .anyMatch(s -> externalId.equals(s.externalId()) && reason.equals(s.reason())),
        externalId + " skipped as " + reason);
  }

  private static Optional<EvidenceItem> find(EvidenceBatch source, String externalId) {
    return source.items().stream().filter(i -> externalId.equals(i.externalId())).findFirst();
  }
}
