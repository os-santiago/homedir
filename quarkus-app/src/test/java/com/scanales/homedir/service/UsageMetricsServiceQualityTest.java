package com.scanales.homedir.service;

import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import java.util.Map;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

@QuarkusTest
public class UsageMetricsServiceQualityTest {

  @Inject UsageMetricsService metrics;

  @BeforeEach
  void reset() {
    metrics.reset();
  }

  @Test
  public void pageViewsCountHumansAndDiscardBots() {
    metrics.recordPageView("/private/profile", "s1", "Mozilla/5.0");
    metrics.recordPageView("/private/profile", "s2", "Googlebot/2.1");
    Map<String, Long> snap = metrics.snapshot();
    Assertions.assertEquals(1L, snap.getOrDefault("page_view:/private/profile", 0L));
    Map<String, Long> discards = metrics.getDiscarded();
    Assertions.assertEquals(1L, discards.getOrDefault("bot", 0L));
  }

  @Test
  public void funnelStepsAreTrackedAndInvalidOnesDiscarded() {
    metrics.recordFunnelStep("community.vote");
    metrics.recordFunnelStep("CFP.SUBMISSION.CREATE");
    metrics.recordFunnelStep(" ");

    Map<String, Long> snap = metrics.snapshot();
    Assertions.assertEquals(1L, snap.getOrDefault("funnel:community.vote", 0L));
    Assertions.assertEquals(1L, snap.getOrDefault("funnel:cfp.submission.create", 0L));
    Assertions.assertNull(snap.get("funnel: "));

    Map<String, Long> discards = metrics.getDiscarded();
    Assertions.assertEquals(1L, discards.getOrDefault("funnel_invalid", 0L));
  }
}
