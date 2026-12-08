package com.scanales.homedir.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.scanales.homedir.challenges.ChallengeProgress;
import com.scanales.homedir.challenges.ChallengeStateSnapshot;
import com.scanales.homedir.community.CommunityLightningStateSnapshot;
import com.scanales.homedir.community.CommunityLightningThread;
import com.scanales.homedir.model.SystemError;
import com.scanales.homedir.reputation.ReputationGaObservationJournalSnapshot;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

public class PersistenceServiceTest {

  @TempDir Path tempDir;

  private PersistenceService service;

  @AfterEach
  void cleanup() {
    if (service != null) {
      service.shutdown();
    }
    System.clearProperty("homedir.data.dir");
  }

  @Test
  void flushWaitsForScheduledRetryAndPersistsFile() throws Exception {
    service = newService();

    Path blockedErrorsPath = tempDir.resolve("system-errors.json");
    Files.createDirectory(blockedErrorsPath);

    service.saveSystemErrors(Map.of("error-1", error("error-1", "First title")));
    assertTrue(waitUntil(() -> service.getQueueStats().writesRetries() > 0, Duration.ofSeconds(5)));

    Files.delete(blockedErrorsPath);
    service.flush();

    Map<String, SystemError> persisted = service.loadSystemErrors();
    assertEquals(1, persisted.size());
    assertEquals("First title", persisted.get("error-1").message);
    assertNull(service.getQueueStats().lastError());
  }

  @Test
  void latestVersionWinsWhenMultipleWritesAreQueued() {
    service = newService();

    service.saveSystemErrors(Map.of("error-1", error("error-1", "Old title")));
    service.saveSystemErrors(Map.of("error-1", error("error-1", "New title")));
    service.flush();

    Map<String, SystemError> persisted = service.loadSystemErrors();
    assertNotNull(persisted.get("error-1"));
    assertEquals("New title", persisted.get("error-1").message);
  }

  @Test
  void knownStateFilesUseSpecificPersistenceLabels() {
    service = newService();

    assertEquals(
        "reputation-ga-observation-journal.json",
        service.logFileLabel(tempDir.resolve("reputation-ga-observation-journal.json")));
  }

  @Test
  void flushDrainsDebouncedPendingWrites() {
    service = newService();
    service.writeCoalesceWindowMs = 5_000L;

    service.saveSystemErrors(Map.of("error-1", error("error-1", "Debounced title")));
    service.flush();

    Map<String, SystemError> persisted = service.loadSystemErrors();
    assertEquals("Debounced title", persisted.get("error-1").message);
  }

  @Test
  void rapidWritesAreCoalescedPerFile() {
    service = newService();
    service.writeCoalesceWindowMs = 400L;

    for (int i = 0; i < 10; i++) {
      service.saveSystemErrors(Map.of("error-1", error("error-1", "Title " + i)));
    }
    service.flush();

    Map<String, SystemError> persisted = service.loadSystemErrors();
    assertEquals("Title 9", persisted.get("error-1").message);
    assertTrue(service.getQueueStats().writesCoalesced() >= 9);
    assertEquals(1, service.getQueueStats().writesOk());
  }

  @Test
  void communityLightningStatePersistsAndLoads() {
    service = newService();

    Instant now = Instant.parse("2026-02-22T12:00:00Z");
    CommunityLightningThread thread =
        new CommunityLightningThread(
            "thread-1",
            "lightning_thread",
            "Platform take",
            "Keep it simple and practical.",
            "member@example.com",
            "Member",
            now,
            now,
            now,
            null,
            2,
            0,
            0);
    CommunityLightningStateSnapshot snapshot =
        new CommunityLightningStateSnapshot(
            CommunityLightningStateSnapshot.CURRENT_SCHEMA_VERSION,
            new java.util.LinkedHashMap<>(Map.of(thread.id(), thread)),
            new java.util.LinkedHashMap<>(),
            new java.util.LinkedHashMap<>(),
            new java.util.LinkedHashMap<>(),
            new java.util.LinkedHashMap<>(),
            new java.util.LinkedHashMap<>(),
            new java.util.LinkedHashMap<>(),
            new java.util.LinkedHashMap<>());

    service.saveCommunityLightningStateSync(snapshot);

    var loaded = service.loadCommunityLightningState();
    assertTrue(loaded.isPresent());
    assertEquals(1, loaded.get().threads().size());
    assertEquals("thread-1", loaded.get().threads().get("thread-1").id());
    assertTrue(service.communityLightningStateLastModifiedMillis() > 0);
  }

  @Test
  void challengeStatePersistsAndLoads() {
    service = newService();

    ChallengeProgress progress =
        new ChallengeProgress(
            "community-scout",
            Map.of("community_vote", 2, "board_profile_open", 1),
            Instant.parse("2026-03-16T00:00:00Z"),
            Instant.parse("2026-03-16T01:00:00Z"),
            null,
            null);
    ChallengeStateSnapshot snapshot =
        new ChallengeStateSnapshot(
            ChallengeStateSnapshot.SCHEMA_VERSION,
            Instant.parse("2026-03-16T01:00:00Z"),
            Map.of("member@example.com", java.util.List.of(progress)));

    service.saveChallengeStateSync(snapshot);

    ChallengeStateSnapshot loaded = service.loadChallengeState().orElseThrow();
    assertEquals(1, loaded.progressByUser().size());
    assertEquals(
        "community-scout",
        loaded.progressByUser().get("member@example.com").getFirst().challengeId());
    assertTrue(service.challengeStateLastModifiedMillis() > 0);
  }

  @Test
  void reputationGaObservationJournalPersistsAndLoads() {
    service = newService();

    ReputationGaObservationJournalSnapshot snapshot =
        new ReputationGaObservationJournalSnapshot(
            ReputationGaObservationJournalSnapshot.SCHEMA_VERSION,
            Instant.parse("2026-03-28T12:00:00Z"),
            "sergio.canales.e@gmail.com",
            true,
            Instant.parse("2026-03-28T12:00:00Z"),
            "sergio.canales.e@gmail.com",
            false,
            null,
            "",
            true,
            Instant.parse("2026-03-28T12:05:00Z"),
            "sergio.canales.e@gmail.com",
            false,
            null,
            "");

    service.saveReputationGaObservationJournalSync(snapshot);

    ReputationGaObservationJournalSnapshot loaded =
        service.loadReputationGaObservationJournal().orElseThrow();
    assertTrue(loaded.weeklyCycleObserved());
    assertTrue(loaded.releaseWindowOneObserved());
    assertFalse(loaded.monthlyCycleObserved());
    assertEquals(2L, loaded.completedChecks());
  }

  private PersistenceService newService() {
    System.setProperty("homedir.data.dir", tempDir.toString());
    PersistenceService ps = new PersistenceService();
    ps.objectMapper = new ObjectMapper();
    ps.init();
    return ps;
  }

  private SystemError error(String id, String message) {
    return new SystemError(id, null, "ERROR", "PersistenceServiceTest", message, null, null, false);
  }

  private boolean waitUntil(BooleanSupplier condition, Duration timeout)
      throws InterruptedException {
    long deadline = System.nanoTime() + timeout.toNanos();
    while (System.nanoTime() < deadline) {
      if (condition.getAsBoolean()) {
        return true;
      }
      Thread.sleep(25);
    }
    return false;
  }
}
