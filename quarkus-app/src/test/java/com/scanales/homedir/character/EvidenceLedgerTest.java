package com.scanales.homedir.character;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class EvidenceLedgerTest {

  private static final String USER = "octocat@example.com";
  private static final Instant OCCURRED = Instant.parse("2026-10-05T15:00:00Z");
  private static final Instant OBSERVED = Instant.parse("2026-12-08T12:00:00Z");

  @TempDir Path dataDir;

  @Test
  void appendsAndQueriesByUser() {
    EvidenceLedger ledger = new EvidenceLedger(dataDir);
    ledger.append(USER, List.of(pr("pr:1"), pr("pr:2")));
    ledger.append("other@example.com", List.of(item("other@example.com", "github", "pr:1")));

    assertEquals(
        List.of("pr:1", "pr:2"),
        ledger.items(USER).stream().map(EvidenceItem::externalId).toList());
    assertEquals(1, ledger.items("other@example.com").size());
    assertTrue(ledger.items("nobody@example.com").isEmpty());
  }

  @Test
  void reimportChangesNothing() throws IOException {
    EvidenceLedger ledger = new EvidenceLedger(dataDir);
    EvidenceLedger.AppendResult first = ledger.append(USER, List.of(pr("pr:1"), pr("pr:2")));
    assertEquals(new EvidenceLedger.AppendResult(2, 0, 0), first);
    Path file = new EvidenceStore(dataDir).fileFor(USER);
    String before = Files.readString(file);
    var modifiedBefore = Files.getLastModifiedTime(file);

    // Same facts observed a day later: same key, so nothing changes, not even the file.
    EvidenceItem reobserved = pr("pr:1", OBSERVED.plusSeconds(86_400));
    EvidenceLedger.AppendResult second = ledger.append(USER, List.of(reobserved, pr("pr:2")));

    assertEquals(new EvidenceLedger.AppendResult(0, 2, 0), second);
    assertEquals(OBSERVED, ledger.items(USER).get(0).observedAt());
    assertEquals(before, Files.readString(file));
    assertEquals(modifiedBefore, Files.getLastModifiedTime(file));
  }

  @Test
  void duplicatesInsideOneBatchAreRecordedOnce() {
    EvidenceLedger ledger = new EvidenceLedger(dataDir);
    EvidenceLedger.AppendResult result = ledger.append(USER, List.of(pr("pr:1"), pr("pr:1")));
    assertEquals(new EvidenceLedger.AppendResult(1, 1, 0), result);
    assertEquals(1, ledger.items(USER).size());
  }

  @Test
  void sameExternalIdFromAnotherSourceIsADifferentItem() {
    EvidenceLedger ledger = new EvidenceLedger(dataDir);
    ledger.append(USER, List.of(item(USER, "github", "pr:1"), item(USER, "gitlab", "pr:1")));
    assertEquals(2, ledger.items(USER).size());
  }

  @Test
  void atMostOneEligibleReviewPerPr() {
    EvidenceLedger ledger = new EvidenceLedger(dataDir);
    EvidenceItem approval = review("review:1", "pr:9", Eligibility.ofEligible());
    EvidenceItem changes = review("review:2", "pr:9", Eligibility.ofEligible());
    EvidenceItem empty =
        review("review:3", "pr:9", Eligibility.ineligible(IneligibilityReason.EMPTY_REVIEW));
    EvidenceItem otherPr = review("review:4", "pr:10", Eligibility.ofEligible());

    EvidenceLedger.AppendResult result =
        ledger.append(USER, List.of(approval, changes, empty, otherPr));

    assertEquals(new EvidenceLedger.AppendResult(3, 0, 1), result);
    assertEquals(
        List.of("review:1", "review:3", "review:4"),
        ledger.items(USER).stream().map(EvidenceItem::externalId).toList());

    // A later import of another eligible review of the same PR is still not recorded.
    EvidenceLedger.AppendResult later =
        ledger.append(USER, List.of(review("review:5", "pr:9", Eligibility.ofEligible())));
    assertEquals(new EvidenceLedger.AppendResult(0, 0, 1), later);
    assertEquals(3, ledger.items(USER).size());
  }

  @Test
  void removeSourceDropsOnlyThatSourceAndPersists() {
    EvidenceLedger ledger = new EvidenceLedger(dataDir);
    ledger.append(
        USER,
        List.of(item(USER, "github", "pr:1"), item(USER, "openbadges", "cert:1"), pr("pr:2")));

    assertEquals(2, ledger.removeSource(USER, "github"));
    assertEquals(0, ledger.removeSource(USER, "github"));

    assertEquals(
        List.of("cert:1"), ledger.items(USER).stream().map(EvidenceItem::externalId).toList());
    assertEquals(
        List.of("cert:1"),
        new EvidenceLedger(dataDir).items(USER).stream().map(EvidenceItem::externalId).toList());

    // After unlinking, a relink can import the same evidence again.
    assertEquals(1, ledger.append(USER, List.of(pr("pr:1"))).appended());
  }

  @Test
  void persistenceRoundTripKeepsEveryField() throws IOException {
    EvidenceItem full =
        EvidenceItem.create(
            USER,
            "github",
            EvidenceKind.REPO_MAINTAINED,
            "repo:5002",
            "https://github.com/octocat/tool",
            "octocat/tool",
            null,
            OCCURRED,
            OBSERVED,
            new EvidenceAttributes("Java", List.of("testing", "automation"), null, 63),
            new Verification(Verification.METHOD_OAUTH_LINKED_API, "api.github.com", OBSERVED),
            Eligibility.ofEligible());
    EvidenceItem ineligible =
        review("review:3", "pr:9", Eligibility.ineligible(IneligibilityReason.EMPTY_REVIEW));
    new EvidenceLedger(dataDir).append(USER, List.of(full, ineligible));

    List<EvidenceItem> reloaded = new EvidenceLedger(dataDir).items(USER);

    assertEquals(List.of(full, ineligible), reloaded);
    Path file = dataDir.resolve("character").resolve("evidence-" + safeKey() + ".json");
    assertTrue(Files.exists(file));
    String json = Files.readString(file);
    assertTrue(json.contains("\"kind\" : \"repo_maintained\""), json);
    assertTrue(json.contains("\"occurredAt\" : \"2026-10-05T15:00:00Z\""), json);
    assertTrue(json.contains("\"reason\" : \"empty-review\""), json);
    assertTrue(json.contains("\"schemaVersion\" : 1"), json);
    try (Stream<Path> files = Files.list(file.getParent())) {
      assertEquals(1, files.count(), "no temporary files are left behind");
    }
  }

  @Test
  void corruptLedgerIsQuarantinedAndTreatedAsEmpty() throws IOException {
    Path file = new EvidenceStore(dataDir).fileFor(USER);
    Files.createDirectories(file.getParent());
    Files.writeString(file, "{ not json");

    EvidenceLedger ledger = new EvidenceLedger(dataDir);
    assertTrue(ledger.items(USER).isEmpty());
    try (Stream<Path> files = Files.list(file.getParent())) {
      assertTrue(files.anyMatch(p -> p.getFileName().toString().contains(".corrupt-")));
    }
    assertEquals(1, ledger.append(USER, List.of(pr("pr:1"))).appended());
  }

  @Test
  void failedWriteChangesNothing() throws IOException {
    // A regular file where the character directory should be makes every write fail.
    Files.writeString(dataDir.resolve("character"), "blocker");
    EvidenceLedger ledger = new EvidenceLedger(dataDir);

    assertThrows(UncheckedIOException.class, () -> ledger.append(USER, List.of(pr("pr:1"))));
    assertTrue(ledger.items(USER).isEmpty());
  }

  @Test
  void rejectsItemsOfAnotherUserAndInvalidArguments() {
    EvidenceLedger ledger = new EvidenceLedger(dataDir);
    List<EvidenceItem> foreign = List.of(item("other@example.com", "github", "pr:1"));
    assertThrows(IllegalArgumentException.class, () -> ledger.append(USER, foreign));
    assertThrows(IllegalArgumentException.class, () -> ledger.items(" "));
    assertThrows(IllegalArgumentException.class, () -> ledger.removeSource(USER, ""));
    assertTrue(ledger.items(USER).isEmpty());
  }

  @Test
  void returnedItemsAreImmutable() {
    EvidenceLedger ledger = new EvidenceLedger(dataDir);
    ledger.append(USER, List.of(pr("pr:1")));
    List<EvidenceItem> items = ledger.items(USER);
    assertThrows(UnsupportedOperationException.class, () -> items.add(pr("pr:2")));
  }

  @Test
  void parallelAppendsOfTheSameItemsProduceExactlyOneCopy() throws Exception {
    EvidenceLedger ledger = new EvidenceLedger(dataDir);
    List<EvidenceItem> items = new ArrayList<>();
    for (int i = 0; i < 25; i++) {
      items.add(pr("pr:" + i));
    }
    for (int i = 0; i < 5; i++) {
      // Eligible reviews of one PR: only one may survive, whichever thread wins.
      items.add(review("review:" + i, "pr:shared", Eligibility.ofEligible()));
    }
    int threads = 12;
    ExecutorService pool = Executors.newFixedThreadPool(threads);
    CountDownLatch start = new CountDownLatch(1);
    try {
      List<Future<EvidenceLedger.AppendResult>> futures = new ArrayList<>();
      for (int t = 0; t < threads; t++) {
        List<EvidenceItem> shuffled = new ArrayList<>(items);
        java.util.Collections.shuffle(shuffled, new java.util.Random(t));
        futures.add(
            pool.submit(
                () -> {
                  start.await();
                  return ledger.append(USER, shuffled);
                }));
      }
      start.countDown();
      int appended = 0;
      for (Future<EvidenceLedger.AppendResult> future : futures) {
        appended += future.get(30, TimeUnit.SECONDS).appended();
      }
      assertEquals(26, appended);
    } finally {
      pool.shutdownNow();
    }

    for (List<EvidenceItem> view :
        List.of(ledger.items(USER), new EvidenceLedger(dataDir).items(USER))) {
      assertEquals(26, view.size());
      Set<EvidenceItem.EvidenceKey> keys = new HashSet<>();
      view.forEach(item -> assertTrue(keys.add(item.key()), "duplicate " + item.key()));
      assertEquals(
          1, view.stream().filter(item -> item.kind() == EvidenceKind.REVIEW_SUBMITTED).count());
    }
  }

  @Test
  void parallelAppendsForDifferentUsersDoNotInterfere() throws Exception {
    EvidenceLedger ledger = new EvidenceLedger(dataDir);
    ExecutorService pool = Executors.newFixedThreadPool(8);
    try {
      List<Future<?>> futures = new ArrayList<>();
      for (int u = 0; u < 8; u++) {
        String user = "user" + u + "@example.com";
        futures.add(
            pool.submit(
                () -> {
                  for (int i = 0; i < 20; i++) {
                    ledger.append(user, List.of(item(user, "github", "pr:" + i)));
                  }
                }));
      }
      for (Future<?> future : futures) {
        future.get(30, TimeUnit.SECONDS);
      }
    } finally {
      pool.shutdownNow();
    }
    EvidenceLedger reloaded = new EvidenceLedger(dataDir);
    for (int u = 0; u < 8; u++) {
      assertEquals(20, reloaded.items("user" + u + "@example.com").size());
    }
  }

  private static String safeKey() {
    return EvidenceStore.safeUserKey(USER);
  }

  private static EvidenceItem pr(String externalId) {
    return pr(externalId, OBSERVED);
  }

  private static EvidenceItem pr(String externalId, Instant observedAt) {
    return EvidenceItem.create(
        USER,
        "github",
        EvidenceKind.PR_MERGED,
        externalId,
        "https://github.com/octo/lib/pull/" + externalId.substring(3),
        "octo/lib",
        null,
        OCCURRED,
        observedAt,
        new EvidenceAttributes("Go", List.of("kubernetes"), 120, null),
        new Verification(Verification.METHOD_OAUTH_LINKED_API, "api.github.com", observedAt),
        Eligibility.ofEligible());
  }

  private static EvidenceItem item(String user, String source, String externalId) {
    return EvidenceItem.create(
        user,
        source,
        EvidenceKind.PR_MERGED,
        externalId,
        null,
        "octo/lib",
        null,
        OCCURRED,
        OBSERVED,
        null,
        new Verification(Verification.METHOD_OAUTH_LINKED_API, "api.github.com", OBSERVED),
        Eligibility.ofEligible());
  }

  private static EvidenceItem review(String externalId, String pr, Eligibility eligibility) {
    return EvidenceItem.create(
        USER,
        "github",
        EvidenceKind.REVIEW_SUBMITTED,
        externalId,
        "https://github.com/octo/lib/pull/9#pullrequestreview-1",
        "octo/lib",
        pr,
        OCCURRED,
        OBSERVED,
        new EvidenceAttributes("Go", List.of(), null, null),
        new Verification(Verification.METHOD_OAUTH_LINKED_API, "api.github.com", OBSERVED),
        eligibility);
  }
}
