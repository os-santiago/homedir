package com.scanales.homedir.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.scanales.homedir.TestDataDir;
import com.scanales.homedir.model.GamificationActivity;
import com.scanales.homedir.model.QuestClass;
import com.scanales.homedir.model.UserProfile;
import io.quarkus.test.common.QuarkusTestResource;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

@QuarkusTest
@QuarkusTestResource(TestDataDir.class)
class UserProfileConcurrencyTest {

  private static final int THREADS = 16;

  @Inject GamificationService gamificationService;
  @Inject UserProfileService userProfileService;
  @Inject QuestService questService;

  @Test
  void parallelQuestCompletionRewardsOnceAndClearsActiveQuest() throws Exception {
    String userId = "concurrent.quest@example.com";
    userProfileService.upsert(userId, "Quest", userId);
    questService.startQuest(userId, "q-002", null);
    assertEquals(List.of("q-002"), userProfileService.find(userId).orElseThrow().getActiveQuests());

    List<Boolean> results =
        runInParallel(
            () -> {
              try {
                questService.completeQuest(userId, "q-002");
                return true;
              } catch (IllegalArgumentException alreadyCompleted) {
                return false;
              }
            });

    assertEquals(1, results.stream().filter(Boolean::booleanValue).count());
    UserProfile profile = userProfileService.find(userId).orElseThrow();
    assertEquals(50, profile.getCurrentXp());
    assertTrue(profile.getActiveQuests().isEmpty());
  }

  @Test
  void parallelIdenticalOnceEverAwardsGrantOnce() throws Exception {
    String userId = "concurrent.once.ever@example.com";

    List<Boolean> results =
        runInParallel(() -> gamificationService.award(userId, GamificationActivity.GITHUB_LINKED));

    assertEquals(1, results.stream().filter(Boolean::booleanValue).count());
    UserProfile profile = userProfileService.find(userId).orElseThrow();
    assertEquals(GamificationActivity.GITHUB_LINKED.xp(), profile.getCurrentXp());
    assertEquals(GamificationActivity.GITHUB_LINKED.xp(), profile.getClassXp(QuestClass.ENGINEER));
    assertEquals(1, countHistory(profile, GamificationActivity.GITHUB_LINKED.title()));
  }

  @Test
  void parallelIdenticalOncePerDayAwardsGrantOnce() throws Exception {
    String userId = "concurrent.daily@example.com";

    List<Boolean> results =
        runInParallel(() -> gamificationService.award(userId, GamificationActivity.DAILY_CHECKIN));

    assertEquals(1, results.stream().filter(Boolean::booleanValue).count());
    UserProfile profile = userProfileService.find(userId).orElseThrow();
    assertEquals(GamificationActivity.DAILY_CHECKIN.xp(), profile.getCurrentXp());
    assertEquals(1, countHistory(profile, GamificationActivity.DAILY_CHECKIN.title()));
  }

  @Test
  void parallelAddXpOfDifferentAmountsSumsExactly() throws Exception {
    String userId = "concurrent.addxp@example.com";
    userProfileService.upsert(userId, "Concurrent", userId);

    ExecutorService pool = Executors.newFixedThreadPool(THREADS);
    CountDownLatch start = new CountDownLatch(1);
    List<Future<?>> futures = new ArrayList<>();
    int expectedTotal = 0;
    try {
      for (int i = 1; i <= THREADS; i++) {
        int amount = i * 7;
        expectedTotal += amount;
        futures.add(
            pool.submit(
                () -> {
                  start.await();
                  return userProfileService.addXp(
                      userId, amount, "Parallel grant " + amount, QuestClass.SCIENTIST);
                }));
      }
      start.countDown();
      for (Future<?> future : futures) {
        future.get(30, TimeUnit.SECONDS);
      }
    } finally {
      pool.shutdownNow();
    }

    UserProfile profile = userProfileService.find(userId).orElseThrow();
    assertEquals(expectedTotal, profile.getCurrentXp());
    assertEquals(expectedTotal, profile.getClassXp(QuestClass.SCIENTIST));
    assertEquals(THREADS, profile.getHistory().size());
  }

  @Test
  void copyHasIndependentCollections() {
    UserProfile original = new UserProfile("copy.user@example.com", "Copy", "copy@x.org", null);
    original.addClassXp(QuestClass.MAGE, 5);
    original.getActivityDailyStamps().put("daily_checkin", "2026-01-01");
    original.setActiveQuests(new ArrayList<>(List.of("q-001")));
    original.addHistoryItem(new UserProfile.QuestHistoryItem("First", 5, "2026-01-01"));

    UserProfile copy = original.copy();
    original.addClassXp(QuestClass.MAGE, 5);
    original.getActivityDailyStamps().put("other", "2026-01-02");
    original.setActiveQuests(new ArrayList<>(List.of("q-001", "q-002")));
    original.addHistoryItem(new UserProfile.QuestHistoryItem("Second", 5, "2026-01-02"));

    assertNotSame(original.getHistory(), copy.getHistory());
    assertEquals(5, copy.getClassXp(QuestClass.MAGE));
    assertEquals(1, copy.getActivityDailyStamps().size());
    assertEquals(List.of("q-001"), copy.getActiveQuests());
    assertEquals(1, copy.getHistory().size());
    assertEquals("copy.user@example.com", copy.getUserId());
  }

  private static <T> List<T> runInParallel(Callable<T> task) throws Exception {
    ExecutorService pool = Executors.newFixedThreadPool(THREADS);
    CountDownLatch start = new CountDownLatch(1);
    List<Future<T>> futures = new ArrayList<>();
    try {
      for (int i = 0; i < THREADS; i++) {
        futures.add(
            pool.submit(
                () -> {
                  start.await();
                  return task.call();
                }));
      }
      start.countDown();
      List<T> results = new ArrayList<>();
      for (Future<T> future : futures) {
        results.add(future.get(30, TimeUnit.SECONDS));
      }
      assertTrue(results.size() == THREADS);
      return results;
    } finally {
      pool.shutdownNow();
    }
  }

  private static long countHistory(UserProfile profile, String title) {
    return profile.getHistory().stream().filter(item -> title.equals(item.title())).count();
  }
}
