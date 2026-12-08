package com.scanales.homedir.private_;

import com.scanales.homedir.economy.EconomyService;
import com.scanales.homedir.security.RateLimitingFilter;
import com.scanales.homedir.service.UsageMetricsService;
import com.scanales.homedir.service.UsageMetricsService.Health;
import com.scanales.homedir.service.UsageMetricsService.Summary;
import com.scanales.homedir.util.AdminUtils;
import io.quarkus.qute.CheckedTemplate;
import io.quarkus.qute.TemplateInstance;
import io.quarkus.runtime.annotations.RegisterForReflection;
import io.quarkus.security.Authenticated;
import io.quarkus.security.identity.SecurityIdentity;
import jakarta.inject.Inject;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.UriBuilder;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.stream.Collectors;
import org.eclipse.microprofile.config.inject.ConfigProperty;

/** Admin page for usage metrics with simple reporting and CSV export. */
@Path("/private/admin/metrics")
public class AdminMetricsResource {

  public record CtaDayRow(
      LocalDate date, long releases, long issues, long kofi, long total, boolean peak) {}

  public record DataHealth(String state, String css, String tooltip) {}

  public record FunnelRow(String id, String label, long count, String conversion) {}

  @RegisterForReflection
  public record StatusPayload(String state, String css, String tooltip, String last, long hash) {}

  public record CtaData(
      long releases,
      long issues,
      long kofi,
      double avgReleases,
      double avgIssues,
      double avgKofi,
      double meanTotal,
      double stdTotal,
      int activeDays,
      List<CtaDayRow> rows,
      int peakCount) {}

  public record MetricsData(
      String lastUpdate,
      String lastUpdateRel,
      long lastUpdateMillis,
      Map<String, Long> discards,
      List<FunnelRow> funnelRows,
      UsageMetricsService.Config config,
      boolean empty,
      String range,
      int schemaVersion,
      long fileSizeBytes,
      Health health,
      DataHealth dataHealth,
      CtaData ctas,
      String ctaQ) {}

  @CheckedTemplate
  static class Templates {
    static native TemplateInstance index(MetricsData data);

    static native TemplateInstance guide();
  }

  @Inject SecurityIdentity identity;

  @Inject UsageMetricsService metrics;

  @Inject com.scanales.homedir.service.PersistenceService persistenceService;

  @Inject EconomyService economyService;

  @Inject RateLimitingFilter rateLimitingFilter;

  @ConfigProperty(name = "homedir.data.dir", defaultValue = "data")
  String dataDirPath;

  @GET
  @Authenticated
  @Produces(MediaType.TEXT_HTML)
  public Response metrics(@QueryParam("range") String range, @QueryParam("ctaQ") String ctaQ) {
    if (!AdminUtils.canViewAdminBackoffice(identity)) {
      return Response.status(Response.Status.FORBIDDEN).build();
    }
    MetricsData data = buildData(range);
    List<CtaDayRow> ctaRows = filterCtaRows(data.ctas().rows(), ctaQ);
    CtaData ctas =
        new CtaData(
            data.ctas().releases(),
            data.ctas().issues(),
            data.ctas().kofi(),
            data.ctas().avgReleases(),
            data.ctas().avgIssues(),
            data.ctas().avgKofi(),
            data.ctas().meanTotal(),
            data.ctas().stdTotal(),
            data.ctas().activeDays(),
            ctaRows,
            data.ctas().peakCount());
    data =
        new MetricsData(
            data.lastUpdate(),
            data.lastUpdateRel(),
            data.lastUpdateMillis(),
            data.discards(),
            data.funnelRows(),
            data.config(),
            data.empty(),
            data.range(),
            data.schemaVersion(),
            data.fileSizeBytes(),
            data.health(),
            data.dataHealth(),
            ctas,
            ctaQ);
    return Response.ok(Templates.index(data)).build();
  }

  @GET
  @Path("persistence")
  @Authenticated
  @Produces(MediaType.APPLICATION_JSON)
  public Response persistence() {
    if (!AdminUtils.canViewAdminBackoffice(identity)) {
      return Response.status(Response.Status.FORBIDDEN).build();
    }
    Map<String, Object> stats = new HashMap<>();
    stats.put("queue", persistenceService.getQueueStats());
    stats.put("diskUsagePct", persistenceService.getDiskUsage());
    stats.put("lowDiskSpace", persistenceService.isLowDiskSpace());
    stats.put("economy", economyService.metrics());
    stats.put("rateLimit", rateLimitingFilter.stats());
    return Response.ok(stats).build();
  }

  @GET
  @Path("status")
  @Authenticated
  @Produces(MediaType.APPLICATION_JSON)
  public Response status(@QueryParam("range") String range) {
    if (!AdminUtils.canViewAdminBackoffice(identity)) {
      return Response.status(Response.Status.FORBIDDEN).build();
    }
    long start = System.currentTimeMillis();
    try {
      MetricsData data = buildData(range);
      metrics.recordRefresh(true, System.currentTimeMillis() - start);
      StatusPayload payload =
          new StatusPayload(
              data.dataHealth().state(),
              data.dataHealth().css(),
              data.dataHealth().tooltip(),
              data.lastUpdateRel(),
              data.lastUpdateMillis());
      return Response.ok(payload).build();
    } catch (Exception e) {
      metrics.recordRefresh(false, System.currentTimeMillis() - start);
      return Response.serverError().build();
    }
  }

  @GET
  @Path("health")
  @Authenticated
  @Produces(MediaType.APPLICATION_JSON)
  public Response health() {
    if (!AdminUtils.canViewAdminBackoffice(identity)) {
      return Response.status(Response.Status.FORBIDDEN).build();
    }
    return Response.ok(metrics.getHealth()).build();
  }

  @GET
  @Path("guide")
  @Authenticated
  @Produces(MediaType.TEXT_HTML)
  public Response guide() {
    if (!AdminUtils.canViewAdminBackoffice(identity)) {
      return Response.status(Response.Status.FORBIDDEN).build();
    }
    return Response.ok(Templates.guide()).build();
  }

  /** Exports the daily CTA table as CSV. The {@code table} parameter only accepts "ctas". */
  @GET
  @Path("export")
  @Authenticated
  @Produces("text/csv")
  public Response export(
      @QueryParam("table") String table,
      @QueryParam("range") String range,
      @QueryParam("q") String query) {
    if (!AdminUtils.canViewAdminBackoffice(identity)) {
      return Response.status(Response.Status.FORBIDDEN).build();
    }
    String tableName = (table == null || table.isBlank()) ? "ctas" : table;
    if (!"ctas".equals(tableName)) {
      return Response.status(Response.Status.BAD_REQUEST).build();
    }
    MetricsData data = buildData(range);
    StringBuilder sb = new StringBuilder();
    List<CtaDayRow> rows = filterCtaRows(data.ctas().rows(), query);
    sb.append("Fecha,Releases,Issues,Ko-fi,Total\n");
    for (CtaDayRow r : rows) {
      sb.append(r.date())
          .append(',')
          .append(r.releases())
          .append(',')
          .append(r.issues())
          .append(',')
          .append(r.kofi())
          .append(',')
          .append(r.total())
          .append('\n');
    }
    String ts = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmm"));
    String safeRange = data.range();
    return Response.ok(sb.toString())
        .header(
            "Content-Disposition",
            "attachment; filename=metrics-" + tableName + "-" + safeRange + "-" + ts + ".csv")
        .build();
  }

  @GET
  @Path("data")
  @Authenticated
  @Produces(MediaType.APPLICATION_JSON)
  public Response downloadData() {
    if (!AdminUtils.canManageAdminBackoffice(identity)) {
      return Response.status(Response.Status.FORBIDDEN).build();
    }
    try {
      java.nio.file.Path dataDir = resolveDataDir();
      java.nio.file.Path file = dataDir.resolve("metrics-v2.json");
      if (!Files.exists(file)) {
        return Response.status(Response.Status.NOT_FOUND).build();
      }
      byte[] json = Files.readAllBytes(file);
      return Response.ok(json)
          .header("Content-Disposition", "attachment; filename=metrics.json")
          .build();
    } catch (Exception e) {
      return Response.serverError().build();
    }
  }

  @POST
  @Path("reset")
  @Authenticated
  public Response resetData() {
    if (!AdminUtils.canManageAdminBackoffice(identity)) {
      return Response.status(Response.Status.FORBIDDEN).build();
    }
    metrics.reset();
    return Response.seeOther(UriBuilder.fromPath("/private/admin/metrics").build()).build();
  }

  private java.nio.file.Path resolveDataDir() {
    String sysProp = System.getProperty("homedir.data.dir");
    String resolved = (sysProp != null && !sysProp.isBlank()) ? sysProp : dataDirPath;
    return Paths.get(resolved);
  }

  private MetricsData buildData(String range) {
    Map<String, Long> snap = metrics.snapshot();
    Summary summary = metrics.getSummary();
    Health health = metrics.getHealth();

    // Use UTC dates to match the way metrics are recorded.
    LocalDate today = LocalDate.now(ZoneOffset.UTC);
    LocalDate start;
    if ("today".equals(range)) {
      start = today;
    } else if ("7".equals(range)) {
      start = today.minusDays(6);
    } else if ("30".equals(range)) {
      start = today.minusDays(29);
    } else {
      start = LocalDate.MIN;
      range = "all";
    }
    List<FunnelRow> funnelRows = buildFunnelRows(snap);
    CtaData ctaData = buildCtaData(snap, start);

    long last = metrics.getLastUpdatedMillis();
    String lastStr = last > 0 ? Instant.ofEpochMilli(last).toString() : "—";
    String lastRel = formatAge(last);

    boolean empty = snap.isEmpty() && ctaData.rows().isEmpty();
    DataHealth dataHealth = computeDataHealth(empty, System.currentTimeMillis() - last, range);

    return new MetricsData(
        lastStr,
        lastRel,
        last,
        summary.discarded(),
        funnelRows,
        metrics.getConfig(),
        empty,
        range,
        metrics.getSchemaVersion(),
        metrics.getFileSizeBytes(),
        health,
        dataHealth,
        ctaData,
        null);
  }

  static List<FunnelRow> buildFunnelRows(Map<String, Long> snap) {
    List<FunnelRow> rows = new ArrayList<>();
    // Core product funnel with canonical keys and compatibility for legacy aliases.
    long loginSuccess = resolveFunnelCount(snap, "login_success", "auth.login.callback");
    rows.add(new FunnelRow("login_success", "Login success", loginSuccess, "100%"));

    long communityVote = resolveFunnelCount(snap, "community_vote", "community.vote");
    rows.add(
        new FunnelRow(
            "community_vote",
            "Community vote",
            communityVote,
            funnelConversion(communityVote, loginSuccess)));

    long communityPropose =
        resolveFunnelCount(snap, "community_propose_submit", "community.submission.create");
    rows.add(
        new FunnelRow(
            "community_propose_submit",
            "Community propose submit",
            communityPropose,
            funnelConversion(communityPropose, loginSuccess)));

    long ltaPost =
        resolveFunnelCount(snap, "community_lightning_post", "community.lightning.thread.create");
    rows.add(
        new FunnelRow(
            "community_lightning_post",
            "LTA thread post",
            ltaPost,
            funnelConversion(ltaPost, loginSuccess)));

    long ltaComment =
        resolveFunnelCount(
            snap, "community_lightning_comment", "community.lightning.comment.create");
    rows.add(
        new FunnelRow(
            "community_lightning_comment",
            "LTA comment",
            ltaComment,
            funnelConversion(ltaComment, loginSuccess)));

    long cfpSubmit = resolveFunnelCount(snap, "cfp_submit", "cfp.submission.create");
    rows.add(
        new FunnelRow(
            "cfp_submit", "CFP submit", cfpSubmit, funnelConversion(cfpSubmit, loginSuccess)));

    long cfpApproved = resolveFunnelCount(snap, "cfp_approved", "cfp.submission.status.accepted");
    rows.add(
        new FunnelRow(
            "cfp_approved",
            "CFP approved",
            cfpApproved,
            funnelConversion(cfpApproved, loginSuccess)));

    long volunteerSubmit =
        resolveFunnelCount(snap, "volunteer_submit", "volunteer.submission.create");
    rows.add(
        new FunnelRow(
            "volunteer_submit",
            "Volunteer submit",
            volunteerSubmit,
            funnelConversion(volunteerSubmit, loginSuccess)));

    long volunteerSelected =
        resolveFunnelCount(snap, "volunteer_selected", "volunteer.submission.status.selected");
    rows.add(
        new FunnelRow(
            "volunteer_selected",
            "Volunteer selected",
            volunteerSelected,
            funnelConversion(volunteerSelected, loginSuccess)));

    long volunteerLoungePost =
        resolveFunnelCount(snap, "volunteer_lounge_post", "volunteer.lounge.post");
    rows.add(
        new FunnelRow(
            "volunteer_lounge_post",
            "Volunteer lounge post",
            volunteerLoungePost,
            funnelConversion(volunteerLoungePost, loginSuccess)));

    long challengeStarted =
        resolveFunnelCountWithPrefix(snap, "challenge.started", "challenge.started.");
    rows.add(
        new FunnelRow(
            "challenge_started",
            "Challenge started",
            challengeStarted,
            funnelConversion(challengeStarted, loginSuccess)));

    long challengeCompleted =
        resolveFunnelCountWithPrefix(snap, "challenge.completed", "challenge.completed.");
    rows.add(
        new FunnelRow(
            "challenge_completed",
            "Challenge completed",
            challengeCompleted,
            funnelConversion(challengeCompleted, loginSuccess)));

    long boardProfileOpen = resolveFunnelCount(snap, "board_profile_open");
    rows.add(
        new FunnelRow(
            "board_profile_open",
            "Board profile open",
            boardProfileOpen,
            funnelConversion(boardProfileOpen, loginSuccess)));
    return rows;
  }

  private static String funnelConversion(long count, long loginSuccess) {
    if (loginSuccess <= 0) {
      return "—";
    }
    double pct = (count * 100.0d) / loginSuccess;
    return String.format(Locale.ROOT, "%.1f%%", pct);
  }

  private static long resolveFunnelCount(
      Map<String, Long> snap, String canonical, String... legacyAliases) {
    long canonicalCount = snap.getOrDefault("funnel:" + canonical, 0L);
    if (canonicalCount > 0 || legacyAliases.length == 0) {
      return canonicalCount;
    }
    long fallbackCount = 0L;
    for (String alias : legacyAliases) {
      fallbackCount += snap.getOrDefault("funnel:" + alias, 0L);
    }
    return fallbackCount;
  }

  private static long resolveFunnelCountWithPrefix(
      Map<String, Long> snap, String canonical, String prefixedCanonical) {
    long canonicalCount = resolveFunnelCount(snap, canonical);
    if (canonicalCount > 0L || prefixedCanonical == null || prefixedCanonical.isBlank()) {
      return canonicalCount;
    }
    String prefix = "funnel:" + prefixedCanonical;
    return snap.entrySet().stream()
        .filter(entry -> entry.getKey() != null && entry.getKey().startsWith(prefix))
        .mapToLong(Map.Entry::getValue)
        .sum();
  }

  private String formatAge(long lastMillis) {
    if (lastMillis <= 0) return "—";
    long secs = (System.currentTimeMillis() - lastMillis) / 1000;
    if (secs < 1) return "justo ahora";
    if (secs < 60) return "hace " + secs + " s";
    long mins = secs / 60;
    if (mins < 60) return "hace " + mins + " min";
    long hours = mins / 60;
    return "hace " + hours + " h";
  }

  private DataHealth computeDataHealth(boolean empty, long ageMillis, String range) {
    if (empty) {
      return new DataHealth("Sin datos", "empty", "No hay datos en este rango/segmento");
    }
    long threshold;
    switch (range) {
      case "today" -> threshold = Duration.ofMinutes(2).toMillis();
      case "7" -> threshold = Duration.ofMinutes(15).toMillis();
      case "30" -> threshold = Duration.ofMinutes(30).toMillis();
      default -> threshold = Duration.ofMinutes(60).toMillis();
    }
    if (ageMillis > threshold) {
      return new DataHealth("Desactualizado", "stale", "Hace mucho que no se actualiza");
    }
    return new DataHealth("OK", "ok", "Datos recientes");
  }

  private CtaData buildCtaData(Map<String, Long> snap, LocalDate start) {
    Map<LocalDate, long[]> perDay = new HashMap<>();
    long totalReleases = 0, totalIssues = 0, totalKofi = 0;
    for (Map.Entry<String, Long> e : snap.entrySet()) {
      if (e.getKey().startsWith("cta:")) {
        String[] parts = e.getKey().split(":");
        if (parts.length == 3) {
          LocalDate d = LocalDate.parse(parts[2]);
          if (!d.isBefore(start)) {
            long[] arr = perDay.computeIfAbsent(d, k -> new long[3]);
            switch (parts[1]) {
              case "releases" -> {
                arr[0] += e.getValue();
                totalReleases += e.getValue();
              }
              case "issues" -> {
                arr[1] += e.getValue();
                totalIssues += e.getValue();
              }
              case "kofi" -> {
                arr[2] += e.getValue();
                totalKofi += e.getValue();
              }
            }
          }
        }
      }
    }
    int activeDays = perDay.size();
    List<CtaDayRow> rows =
        perDay.entrySet().stream()
            .map(
                e -> {
                  long rel = e.getValue()[0];
                  long iss = e.getValue()[1];
                  long kof = e.getValue()[2];
                  long total = rel + iss + kof;
                  return new CtaDayRow(e.getKey(), rel, iss, kof, total, false);
                })
            .sorted(Comparator.comparing(CtaDayRow::date).reversed())
            .collect(Collectors.toList());
    double meanTotal =
        activeDays > 0 ? rows.stream().mapToLong(CtaDayRow::total).average().orElse(0) : 0;
    double std = 0;
    if (activeDays > 0) {
      double m = meanTotal;
      std = Math.sqrt(rows.stream().mapToDouble(r -> Math.pow(r.total - m, 2)).sum() / activeDays);
    }
    double avgRel = activeDays > 0 ? (double) totalReleases / activeDays : 0;
    double avgIss = activeDays > 0 ? (double) totalIssues / activeDays : 0;
    double avgKof = activeDays > 0 ? (double) totalKofi / activeDays : 0;
    Set<LocalDate> peaks =
        rows.stream()
            .sorted(Comparator.comparingLong(CtaDayRow::total).reversed())
            .limit(3)
            .map(CtaDayRow::date)
            .collect(Collectors.toSet());
    int peakCount = peaks.size();
    rows =
        rows.stream()
            .map(
                r ->
                    new CtaDayRow(
                        r.date(),
                        r.releases(),
                        r.issues(),
                        r.kofi(),
                        r.total(),
                        peaks.contains(r.date())))
            .collect(Collectors.toList());
    return new CtaData(
        totalReleases,
        totalIssues,
        totalKofi,
        avgRel,
        avgIss,
        avgKof,
        meanTotal,
        std,
        activeDays,
        rows,
        peakCount);
  }

  private List<CtaDayRow> filterCtaRows(List<CtaDayRow> rows, String query) {
    if (query == null || query.isBlank()) {
      return rows;
    }
    String q = query.toLowerCase();
    return rows.stream()
        .filter(
            r ->
                r.date().toString().contains(q)
                    || ("releases".contains(q) && r.releases() > 0)
                    || ("issues".contains(q) && r.issues() > 0)
                    || (("ko-fi".contains(q) || "kofi".contains(q)) && r.kofi() > 0))
        .collect(Collectors.toList());
  }
}
