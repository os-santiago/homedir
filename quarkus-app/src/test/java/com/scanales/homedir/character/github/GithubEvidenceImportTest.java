package com.scanales.homedir.character.github;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.scanales.homedir.character.EvidenceBatch;
import com.scanales.homedir.character.EvidenceItem;
import com.scanales.homedir.character.EvidenceKind;
import com.scanales.homedir.character.EvidenceLedger;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Fixture import end to end: adapter into ledger, offline. */
class GithubEvidenceImportTest {

  @TempDir Path dataDir;

  @Test
  void importingTheFixturesTwiceRecordsEachFactOnceWithOneReviewPerPr() {
    GithubEvidenceSource source = new GithubEvidenceSource();
    EvidenceLedger ledger = new EvidenceLedger(dataDir);
    String user = GithubFixtures.USER_ID;

    EvidenceBatch first =
        source.toEvidence(
            GithubFixtures.octocat(),
            GithubFixtures.snapshot(),
            Instant.parse("2026-12-08T12:00:00Z"));
    EvidenceLedger.AppendResult imported = ledger.append(user, first.items());

    // Reviews 8001 and 8002 are both eligible reviews of PR 7400; only the first one is kept.
    assertEquals(first.items().size() - 1, imported.appended());
    assertEquals(1, imported.extraReviews());
    List<EvidenceItem> afterFirst = ledger.items(user);
    assertEquals(
        1,
        afterFirst.stream()
            .filter(i -> i.kind() == EvidenceKind.REVIEW_SUBMITTED)
            .filter(i -> i.eligibility().eligible())
            .filter(i -> "pr:7400".equals(i.parentExternalId()))
            .count());
    assertTrue(afterFirst.stream().anyMatch(i -> "review:8001".equals(i.externalId())));

    EvidenceBatch second =
        source.toEvidence(
            GithubFixtures.octocat(),
            GithubFixtures.snapshot(),
            Instant.parse("2026-12-09T12:00:00Z"));
    EvidenceLedger.AppendResult reimported = ledger.append(user, second.items());

    assertEquals(0, reimported.appended());
    assertEquals(afterFirst, ledger.items(user));
    assertEquals(afterFirst, new EvidenceLedger(dataDir).items(user));

    assertEquals(afterFirst.size(), ledger.removeSource(user, GithubEvidenceSource.SOURCE_ID));
    assertTrue(new EvidenceLedger(dataDir).items(user).isEmpty());
  }
}
