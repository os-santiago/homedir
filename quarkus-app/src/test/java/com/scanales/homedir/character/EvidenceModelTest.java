package com.scanales.homedir.character;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Instant;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import org.junit.jupiter.api.Test;

class EvidenceModelTest {

  private static final Instant AT = Instant.parse("2026-10-05T15:00:00Z");

  @Test
  void evidenceKindsUseRulesetCodes() {
    assertEquals("pr_merged", EvidenceKind.PR_MERGED.code());
    assertEquals(EvidenceKind.REVIEW_SUBMITTED, EvidenceKind.fromCode("review_submitted"));
    assertEquals(EvidenceKind.CERTIFICATION, EvidenceKind.fromCode("CERTIFICATION"));
    assertThrows(IllegalArgumentException.class, () -> EvidenceKind.fromCode("stars"));
    assertThrows(IllegalArgumentException.class, () -> EvidenceKind.fromCode(null));
  }

  @Test
  void ineligibilityCodesAreUniqueAndIncludeTheRulesetReasons() {
    List<String> codes =
        Arrays.stream(IneligibilityReason.values()).map(IneligibilityReason::code).toList();
    assertEquals(codes.size(), new HashSet<>(codes).size());
    assertTrue(
        codes.containsAll(
            List.of(
                "self-merged-own-repo",
                "fork-owned-by-user",
                "bot-author",
                "own-pr-review",
                "empty-review",
                "not-planned",
                "release-rate-limited",
                "no-external-contributors")));
  }

  @Test
  void eligibilityInvariants() {
    assertTrue(Eligibility.ofEligible().eligible());
    assertNull(Eligibility.ofEligible().reason());
    assertEquals("eligible", Eligibility.ofEligible().label());
    Eligibility bot = Eligibility.ineligible(IneligibilityReason.BOT_AUTHOR);
    assertFalse(bot.eligible());
    assertEquals("ineligible:bot-author", bot.label());
    assertThrows(IllegalArgumentException.class, () -> new Eligibility(true, "bot-author"));
    assertThrows(IllegalArgumentException.class, () -> new Eligibility(false, " "));
  }

  @Test
  void attributesAreNormalized() {
    EvidenceAttributes attributes =
        new EvidenceAttributes(" ", java.util.Arrays.asList("CLI", "cli", null, " ", "Ai"), 3, 0);
    assertNull(attributes.language());
    assertEquals(List.of("ai", "cli"), attributes.topics());
    assertThrows(IllegalArgumentException.class, () -> new EvidenceAttributes(null, null, -1, 0));
    assertThrows(IllegalArgumentException.class, () -> new EvidenceAttributes(null, null, 0, -1));
  }

  @Test
  void contentHashIgnoresObservationButCoversFacts() {
    EvidenceItem base = item(AT, Eligibility.ofEligible(), 120);
    EvidenceItem reobserved = item(AT.plusSeconds(3_600), Eligibility.ofEligible(), 120);
    EvidenceItem resized = item(AT, Eligibility.ofEligible(), 121);
    EvidenceItem ineligible =
        item(AT, Eligibility.ineligible(IneligibilityReason.ZERO_LINE_CHANGE), 120);

    assertEquals(base.contentHash(), reobserved.contentHash());
    assertNotEquals(base.contentHash(), resized.contentHash());
    assertNotEquals(base.contentHash(), ineligible.contentHash());
    assertEquals(new EvidenceItem.EvidenceKey("github", "pr:1"), base.key());
  }

  @Test
  void itemRequiresIdentityAndProvenance() {
    Verification verification = new Verification(Verification.METHOD_OAUTH_LINKED_API, "x", AT);
    assertThrows(
        IllegalArgumentException.class,
        () ->
            EvidenceItem.create(
                "u",
                "github",
                EvidenceKind.PR_MERGED,
                " ",
                null,
                null,
                null,
                AT,
                AT,
                null,
                verification,
                Eligibility.ofEligible()));
    assertThrows(
        NullPointerException.class,
        () ->
            EvidenceItem.create(
                "u",
                "github",
                EvidenceKind.PR_MERGED,
                "pr:1",
                null,
                null,
                null,
                AT,
                AT,
                null,
                null,
                Eligibility.ofEligible()));
    assertThrows(IllegalArgumentException.class, () -> new Verification(" ", "api.github.com", AT));
  }

  @Test
  void sourceAccountPrefersStableIdAndComparesLoginsCaseInsensitively() {
    SourceAccount withId = new SourceAccount("u", "Octocat", "583231");
    assertTrue(withId.matches("someone-else", "583231"));
    assertFalse(withId.matches("octocat", "1"));
    assertTrue(withId.matches("OCTOCAT", null));
    SourceAccount loginOnly = new SourceAccount("u", "octocat", " ");
    assertNull(loginOnly.accountId());
    assertTrue(loginOnly.matches("OctoCat", "583231"));
    assertFalse(loginOnly.matches(null, null));
    assertThrows(IllegalArgumentException.class, () -> new SourceAccount("u", " ", null));
    assertThrows(IllegalArgumentException.class, () -> new SourceAccount(null, "x", null));
  }

  @Test
  void safeUserKeyIsFileSafeAndCollisionResistant() {
    String key = EvidenceStore.safeUserKey("Octo.Cat+tag@example.com");
    assertTrue(key.matches("[a-z0-9._-]+"), key);
    assertTrue(key.startsWith("octo.cat_tag_example.com-"), key);
    assertNotEquals(EvidenceStore.safeUserKey("a@b.c"), EvidenceStore.safeUserKey("a_b.c"));
    assertFalse(EvidenceStore.safeUserKey("../../etc/passwd").contains("/"));
    assertTrue(EvidenceStore.safeUserKey("x".repeat(200)).length() < 70);
    assertTrue(EvidenceStore.safeUserKey("@@@").matches("[0-9a-f]{12}"));
    assertThrows(IllegalArgumentException.class, () -> EvidenceStore.safeUserKey(" "));
  }

  private static EvidenceItem item(Instant observedAt, Eligibility eligibility, int size) {
    return EvidenceItem.create(
        "u",
        "github",
        EvidenceKind.PR_MERGED,
        "pr:1",
        "https://github.com/octo/lib/pull/1",
        "octo/lib",
        null,
        AT,
        observedAt,
        new EvidenceAttributes("Go", List.of(), size, null),
        new Verification(Verification.METHOD_OAUTH_LINKED_API, "api.github.com", observedAt),
        eligibility);
  }
}
