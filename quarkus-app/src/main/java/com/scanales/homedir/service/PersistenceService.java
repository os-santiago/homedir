package com.scanales.homedir.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.scanales.homedir.challenges.ChallengeStateSnapshot;
import com.scanales.homedir.community.CommunityLightningStateSnapshot;
import com.scanales.homedir.community.CommunitySubmission;
import com.scanales.homedir.economy.EconomyStateSnapshot;
import com.scanales.homedir.model.SystemError;
import com.scanales.homedir.model.UserProfile;
import com.scanales.homedir.reputation.ReputationGaObservationJournalSnapshot;
import com.scanales.homedir.reputation.ReputationStateSnapshot;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Map;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

/**
 * Persists application data to JSON files using an asynchronous writer. All write operations are
 * queued on a single thread to avoid blocking user interactions.
 */
@ApplicationScoped
public class PersistenceService {

  private static final Logger LOG = Logger.getLogger(PersistenceService.class);

  @Inject ObjectMapper objectMapper;

  private ObjectMapper mapper;
  private BlockingQueue<Runnable> queue;
  private ThreadPoolExecutor executor;
  private ScheduledExecutorService retryScheduler;

  @ConfigProperty(name = "persist.queue.max", defaultValue = "10000")
  int queueMax = 10000;

  @ConfigProperty(name = "persist.coalesce.window-ms", defaultValue = "350")
  long writeCoalesceWindowMs = 350L;

  @ConfigProperty(name = "persist.coalesce.max-pending-files", defaultValue = "4096")
  int writeCoalesceMaxPendingFiles = 4096;

  // Durability / validation knobs. Defaults are conservative for sync writes,
  // while async fsync is opt-in to avoid surprising latency until we add write coalescing.
  @ConfigProperty(name = "persist.verify-json.enabled", defaultValue = "true")
  boolean verifyJsonEnabled = true;

  @ConfigProperty(name = "persist.fsync.sync.enabled", defaultValue = "true")
  boolean fsyncSyncEnabled = true;

  @ConfigProperty(name = "persist.fsync.async.enabled", defaultValue = "false")
  boolean fsyncAsyncEnabled = false;

  private final AtomicLong writesOk = new AtomicLong();
  private final AtomicLong writesFail = new AtomicLong();
  private final AtomicLong writesRetries = new AtomicLong();
  private final AtomicLong writesCoalesced = new AtomicLong();
  private final AtomicLong writesCoalesceBypassed = new AtomicLong();
  private final AtomicLong queueDropped = new AtomicLong();
  private volatile String lastError;
  private volatile String lastWriteFile;
  private final AtomicLong lastWriteAtMillis = new AtomicLong();
  private final AtomicLong lastWriteDurationMs = new AtomicLong();
  private final AtomicLong lastWriteBytes = new AtomicLong();

  @ConfigProperty(name = "homedir.data.dir", defaultValue = "data")
  String dataDirPath = "data";

  private Path dataDir;
  private Path profilesFile;
  private Path systemErrorsFile;
  private Path economyStateFile;
  private Path challengeStateFile;
  private Path reputationStateFile;
  private Path reputationGaObservationJournalFile;
  private Path communitySubmissionsFile;
  private Path communityLightningStateFile;

  private volatile boolean lowDiskSpace;
  private static final long MIN_FREE_BYTES = 50L * 1024 * 1024; // 50 MB
  private static final int MAX_WRITE_ATTEMPTS = 3;
  private static final long INITIAL_RETRY_BACKOFF_MS = 250L;
  private static final long FLUSH_TIMEOUT_MS = 15000L;
  private final AtomicInteger scheduledRetries = new AtomicInteger();

  // Universal backup system configuration
  @ConfigProperty(name = "persistence.backups.enabled", defaultValue = "true")
  boolean universalBackupsEnabled = true;

  @ConfigProperty(name = "persistence.backups.max-files", defaultValue = "100")
  int universalBackupsMaxFiles = 100;

  @ConfigProperty(name = "persistence.backups.min-interval-ms", defaultValue = "300000")
  long universalBackupsMinIntervalMs = 300_000L;

  @ConfigProperty(name = "persistence.backups.include-profiles", defaultValue = "true")
  boolean backupProfiles = true;

  @ConfigProperty(name = "persistence.backups.include-economy", defaultValue = "true")
  boolean backupEconomy = true;

  @ConfigProperty(name = "persistence.backups.include-challenges", defaultValue = "true")
  boolean backupChallenges = true;

  @ConfigProperty(name = "persistence.backups.include-community", defaultValue = "true")
  boolean backupCommunity = true;

  // Universal backup directories
  private Path profilesBackupsDir;
  private Path economyBackupsDir;
  private Path challengesBackupsDir;
  private Path communityBackupsDir;

  // Track last backup time per type
  private final ConcurrentHashMap<String, AtomicLong> lastBackupTimes = new ConcurrentHashMap<>();

  @PostConstruct
  void init() {
    String sysProp = System.getProperty("homedir.data.dir");
    if (sysProp != null && !sysProp.isBlank()) {
      dataDirPath = sysProp;
    }
    mapper =
        objectMapper
            .copy()
            .enable(SerializationFeature.INDENT_OUTPUT)
            .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)
            .registerModule(new JavaTimeModule());

    dataDir = Paths.get(dataDirPath);
    profilesFile = dataDir.resolve("user-profiles.json");
    systemErrorsFile = dataDir.resolve("system-errors.json");
    economyStateFile = dataDir.resolve("economy-state.json");
    challengeStateFile = dataDir.resolve("challenge-state.json");
    reputationStateFile = dataDir.resolve("reputation-state.json");
    reputationGaObservationJournalFile = dataDir.resolve("reputation-ga-observation-journal.json");
    communitySubmissionsFile =
        dataDir.resolve("community").resolve("submissions").resolve("pending.json");
    communityLightningStateFile =
        dataDir.resolve("community").resolve("lightning").resolve("state.json");

    try {
      Files.createDirectories(dataDir);

      // Initialize universal backup directories
      Path backupsRoot = dataDir.resolve("backups");
      profilesBackupsDir = backupsRoot.resolve("profiles");
      economyBackupsDir = backupsRoot.resolve("economy");
      challengesBackupsDir = backupsRoot.resolve("challenges");
      communityBackupsDir = backupsRoot.resolve("community");

      Files.createDirectories(profilesBackupsDir);
      Files.createDirectories(economyBackupsDir);
      Files.createDirectories(challengesBackupsDir);
      Files.createDirectories(communityBackupsDir);

      LOG.infov("Using data directory {0}", dataDir.toAbsolutePath());
      try (var stream = Files.list(dataDir)) {
        if (stream.findAny().isPresent()) {
          LOG.info("Persistence data found");
        } else {
          LOG.info("Data directory is empty");
        }
      }
    } catch (IOException e) {
      LOG.error("Unable to initialize data directory", e);
    }
    if (queueMax <= 0) {
      queueMax = 10000;
    }
    queue = new ArrayBlockingQueue<>(queueMax);
    executor =
        new ThreadPoolExecutor(
            1,
            1,
            0L,
            TimeUnit.MILLISECONDS,
            queue,
            r -> {
              Thread t = new Thread(r, "persistence-writer");
              t.setDaemon(true);
              return t;
            });
    retryScheduler =
        Executors.newSingleThreadScheduledExecutor(
            r -> {
              Thread t = new Thread(r, "persistence-retry");
              t.setDaemon(true);
              return t;
            });
  }

  @PreDestroy
  void shutdown() {
    flush();

    retryScheduler.shutdown();
    try {
      if (!retryScheduler.awaitTermination(5, TimeUnit.SECONDS)) {
        LOG.warn("persistence_retry_scheduler_shutdown_timeout");
        retryScheduler.shutdownNow();
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      retryScheduler.shutdownNow();
    }

    executor.shutdown();
    try {
      if (!executor.awaitTermination(5, TimeUnit.SECONDS)) {
        LOG.warn("persistence_writer_shutdown_timeout");
        executor.shutdownNow();
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      executor.shutdownNow();
    }
  }

  /** Returns whether the storage has critically low free space. */
  public boolean isLowDiskSpace() {
    return lowDiskSpace;
  }

  /** Persists user profiles asynchronously. */
  public void saveUserProfiles(Map<String, UserProfile> profiles) {
    maybeBackup("user-profiles", profilesFile, profilesBackupsDir, backupProfiles);
    scheduleWrite(profilesFile, profiles);
  }

  /** Loads user profiles from disk or returns an empty map if none. */
  public Map<String, UserProfile> loadUserProfiles() {
    return read(profilesFile, new TypeReference<Map<String, UserProfile>>() {});
  }

  /** Persists system errors synchronously (or async) */
  public void saveSystemErrors(Map<String, SystemError> errors) {
    scheduleWrite(systemErrorsFile, errors);
  }

  /** Loads system errors */
  public Map<String, SystemError> loadSystemErrors() {
    return read(systemErrorsFile, new TypeReference<Map<String, SystemError>>() {});
  }

  /** Persists economy state asynchronously. */
  public void saveEconomyState(EconomyStateSnapshot state) {
    maybeBackup("economy-state", economyStateFile, economyBackupsDir, backupEconomy);
    scheduleWrite(economyStateFile, state == null ? EconomyStateSnapshot.empty() : state);
  }

  /** Persists economy state synchronously. */
  public void saveEconomyStateSync(EconomyStateSnapshot state) {
    maybeBackup("economy-state", economyStateFile, economyBackupsDir, backupEconomy);
    writeSync(economyStateFile, state == null ? EconomyStateSnapshot.empty() : state);
  }

  /** Loads economy state from disk if present. */
  public java.util.Optional<EconomyStateSnapshot> loadEconomyState() {
    if (economyStateFile == null || !Files.exists(economyStateFile)) {
      return java.util.Optional.empty();
    }
    try {
      return java.util.Optional.ofNullable(
          mapper.readValue(economyStateFile.toFile(), EconomyStateSnapshot.class));
    } catch (IOException e) {
      LOG.errorf(e, "Failed to read %s", logFileLabel(economyStateFile));
      return java.util.Optional.empty();
    }
  }

  /** Last modified timestamp for economy state file, or -1 when unavailable. */
  public long economyStateLastModifiedMillis() {
    try {
      if (economyStateFile == null || !Files.exists(economyStateFile)) {
        return -1L;
      }
      return Files.getLastModifiedTime(economyStateFile).toMillis();
    } catch (IOException e) {
      return -1L;
    }
  }

  /** Size in bytes for economy state file, or -1 when unavailable. */
  public long economyStateSizeBytes() {
    return fileSize(economyStateFile);
  }

  /** Absolute path for economy state file. */
  public String economyStatePath() {
    return economyStateFile == null ? null : economyStateFile.toAbsolutePath().toString();
  }

  /** Persists challenge state asynchronously. */
  public void saveChallengeState(ChallengeStateSnapshot state) {
    maybeBackup("challenge-state", challengeStateFile, challengesBackupsDir, backupChallenges);
    scheduleWrite(challengeStateFile, state == null ? ChallengeStateSnapshot.empty() : state);
  }

  /** Persists challenge state synchronously. */
  public void saveChallengeStateSync(ChallengeStateSnapshot state) {
    maybeBackup("challenge-state", challengeStateFile, challengesBackupsDir, backupChallenges);
    writeSync(challengeStateFile, state == null ? ChallengeStateSnapshot.empty() : state);
  }

  /** Loads challenge state from disk if present. */
  public java.util.Optional<ChallengeStateSnapshot> loadChallengeState() {
    if (challengeStateFile == null || !Files.exists(challengeStateFile)) {
      return java.util.Optional.empty();
    }
    try {
      return java.util.Optional.ofNullable(
          mapper.readValue(challengeStateFile.toFile(), ChallengeStateSnapshot.class));
    } catch (IOException e) {
      LOG.errorf(e, "Failed to read %s", logFileLabel(challengeStateFile));
      return java.util.Optional.empty();
    }
  }

  /** Last modified timestamp for challenge state file, or -1 when unavailable. */
  public long challengeStateLastModifiedMillis() {
    try {
      if (challengeStateFile == null || !Files.exists(challengeStateFile)) {
        return -1L;
      }
      return Files.getLastModifiedTime(challengeStateFile).toMillis();
    } catch (IOException e) {
      return -1L;
    }
  }

  /** Persists reputation engine state asynchronously. */
  public void saveReputationState(ReputationStateSnapshot state) {
    scheduleWrite(reputationStateFile, state == null ? ReputationStateSnapshot.empty() : state);
  }

  /** Persists reputation engine state synchronously. */
  public void saveReputationStateSync(ReputationStateSnapshot state) {
    writeSync(reputationStateFile, state == null ? ReputationStateSnapshot.empty() : state);
  }

  /** Loads reputation engine state from disk if present. */
  public java.util.Optional<ReputationStateSnapshot> loadReputationState() {
    if (reputationStateFile == null || !Files.exists(reputationStateFile)) {
      return java.util.Optional.empty();
    }
    try {
      return java.util.Optional.ofNullable(
          mapper.readValue(reputationStateFile.toFile(), ReputationStateSnapshot.class));
    } catch (IOException e) {
      LOG.errorf(e, "Failed to read %s", logFileLabel(reputationStateFile));
      return java.util.Optional.empty();
    }
  }

  /** Last modified timestamp for reputation state file, or -1 when unavailable. */
  public long reputationStateLastModifiedMillis() {
    try {
      if (reputationStateFile == null || !Files.exists(reputationStateFile)) {
        return -1L;
      }
      return Files.getLastModifiedTime(reputationStateFile).toMillis();
    } catch (IOException e) {
      return -1L;
    }
  }

  /** Persists reputation GA observation journal asynchronously. */
  public void saveReputationGaObservationJournal(ReputationGaObservationJournalSnapshot state) {
    scheduleWrite(
        reputationGaObservationJournalFile,
        state == null ? ReputationGaObservationJournalSnapshot.empty() : state);
  }

  /** Persists reputation GA observation journal synchronously. */
  public void saveReputationGaObservationJournalSync(ReputationGaObservationJournalSnapshot state) {
    writeSync(
        reputationGaObservationJournalFile,
        state == null ? ReputationGaObservationJournalSnapshot.empty() : state);
  }

  /** Loads reputation GA observation journal from disk if present. */
  public java.util.Optional<ReputationGaObservationJournalSnapshot>
      loadReputationGaObservationJournal() {
    if (reputationGaObservationJournalFile == null
        || !Files.exists(reputationGaObservationJournalFile)) {
      return java.util.Optional.empty();
    }
    try {
      return java.util.Optional.ofNullable(
          mapper.readValue(
              reputationGaObservationJournalFile.toFile(),
              ReputationGaObservationJournalSnapshot.class));
    } catch (IOException e) {
      LOG.errorf(e, "Failed to read %s", logFileLabel(reputationGaObservationJournalFile));
      return java.util.Optional.empty();
    }
  }

  /** Persists community submissions asynchronously. */
  public void saveCommunitySubmissions(Map<String, CommunitySubmission> submissions) {
    maybeBackup(
        "community-submissions", communitySubmissionsFile, communityBackupsDir, backupCommunity);
    scheduleWrite(communitySubmissionsFile, submissions);
  }

  /** Persists community submissions synchronously. */
  public void saveCommunitySubmissionsSync(Map<String, CommunitySubmission> submissions) {
    maybeBackup(
        "community-submissions", communitySubmissionsFile, communityBackupsDir, backupCommunity);
    writeSync(communitySubmissionsFile, submissions);
  }

  /** Loads community submissions from disk or returns an empty map if none. */
  public Map<String, CommunitySubmission> loadCommunitySubmissions() {
    return read(communitySubmissionsFile, new TypeReference<Map<String, CommunitySubmission>>() {});
  }

  /** Last modified timestamp for community submissions file, or -1 when unavailable. */
  public long communitySubmissionsLastModifiedMillis() {
    try {
      if (!Files.exists(communitySubmissionsFile)) {
        return -1L;
      }
      return Files.getLastModifiedTime(communitySubmissionsFile).toMillis();
    } catch (IOException e) {
      return -1L;
    }
  }

  /** Persists community lightning state asynchronously. */
  public void saveCommunityLightningState(CommunityLightningStateSnapshot state) {
    scheduleWrite(
        communityLightningStateFile,
        state == null ? CommunityLightningStateSnapshot.empty() : state);
  }

  /** Persists community lightning state synchronously. */
  public void saveCommunityLightningStateSync(CommunityLightningStateSnapshot state) {
    writeSync(
        communityLightningStateFile,
        state == null ? CommunityLightningStateSnapshot.empty() : state);
  }

  /** Loads community lightning state from disk if present. */
  public java.util.Optional<CommunityLightningStateSnapshot> loadCommunityLightningState() {
    if (communityLightningStateFile == null || !Files.exists(communityLightningStateFile)) {
      return java.util.Optional.empty();
    }
    try {
      return java.util.Optional.ofNullable(
          mapper.readValue(
              communityLightningStateFile.toFile(), CommunityLightningStateSnapshot.class));
    } catch (IOException e) {
      LOG.errorf(e, "Failed to read %s", logFileLabel(communityLightningStateFile));
      return java.util.Optional.empty();
    }
  }

  /** Last modified timestamp for community lightning state file, or -1 when unavailable. */
  public long communityLightningStateLastModifiedMillis() {
    return fileLastModifiedMillis(communityLightningStateFile);
  }

  /** Percentage of disk usage for the data directory (0-100). */
  public double getDiskUsage() {
    File f = dataDir.toFile();
    long total = f.getTotalSpace();
    long free = f.getUsableSpace();
    if (total == 0) {
      return 0d;
    }
    return ((double) (total - free) / (double) total);
  }

  public record QueueStats(
      int depth,
      int max,
      long oldestAgeMs,
      long writesOk,
      long writesFail,
      long writesRetries,
      long writesCoalesced,
      long writesCoalesceBypassed,
      long droppedDueCapacity,
      String lastError,
      String lastWriteFile,
      long lastWriteAtMillis,
      long lastWriteDurationMs,
      long lastWriteBytes) {}

  public QueueStats getQueueStats() {
    long oldest = 0L;
    Runnable head = queue == null ? null : queue.peek();
    if (head instanceof QueueItem qi) {
      oldest = System.currentTimeMillis() - qi.enqueued;
    }
    return new QueueStats(
        queue == null ? 0 : queue.size(),
        queueMax,
        oldest,
        writesOk.get(),
        writesFail.get(),
        writesRetries.get(),
        writesCoalesced.get(),
        writesCoalesceBypassed.get(),
        queueDropped.get(),
        lastError,
        lastWriteFile,
        lastWriteAtMillis.get(),
        lastWriteDurationMs.get(),
        lastWriteBytes.get());
  }

  // Version tracking for files to prevent stale overwrites and coalesce writes
  private final ConcurrentHashMap<Path, AtomicLong> fileVersions = new ConcurrentHashMap<>();
  private final ConcurrentHashMap<Path, PendingWrite> pendingWrites = new ConcurrentHashMap<>();
  private final ConcurrentHashMap<Path, ScheduledFuture<?>> debounceFutures =
      new ConcurrentHashMap<>();

  private void scheduleWrite(Path file, Object data) {
    AtomicLong versionCounter = fileVersions.computeIfAbsent(file, k -> new AtomicLong(0));
    long version = versionCounter.incrementAndGet();
    PendingWrite pending = new PendingWrite(data, version);
    PendingWrite previous = pendingWrites.put(file, pending);
    if (previous != null) {
      writesCoalesced.incrementAndGet();
    }

    if (writeCoalesceWindowMs <= 0L) {
      pendingWrites.remove(file, pending);
      cancelDebounceFuture(file);
      scheduleWriteAttempt(file, data, version, 1, INITIAL_RETRY_BACKOFF_MS);
      return;
    }

    if (writeCoalesceMaxPendingFiles > 0
        && pendingWrites.size() > writeCoalesceMaxPendingFiles
        && previous == null) {
      // Backpressure: do not let pending debounced state grow unbounded by file key.
      writesCoalesceBypassed.incrementAndGet();
      pendingWrites.remove(file, pending);
      cancelDebounceFuture(file);
      scheduleWriteAttempt(file, data, version, 1, INITIAL_RETRY_BACKOFF_MS);
      return;
    }

    ScheduledFuture<?> future =
        retryScheduler.schedule(
            () -> dispatchDebouncedWrite(file, version),
            writeCoalesceWindowMs,
            TimeUnit.MILLISECONDS);
    ScheduledFuture<?> previousFuture = debounceFutures.put(file, future);
    if (previousFuture != null && !previousFuture.isDone()) {
      previousFuture.cancel(false);
    }
  }

  private void scheduleWriteAttempt(
      Path file, Object data, long version, int attempt, long backoffMillis) {
    QueueItem item = new QueueItem(() -> writeOnce(file, data, version, attempt, backoffMillis));
    try {
      executor.execute(item);
    } catch (RejectedExecutionException e) {
      queueDropped.incrementAndGet();
      lastError = "queue_full";
      LOG.warnf("Persistence queue full - dropping write for %s", logFileLabel(file));
    }
  }

  private void writeOnce(Path file, Object data, long version, int attempt, long backoffMillis) {
    // Stale check: if a newer version has been scheduled, skip this write.
    // This handles both optimization (skipping intermediate states) and correctness
    // (preventing stale retries).
    AtomicLong currentCounter = fileVersions.get(file);
    if (currentCounter != null && currentCounter.get() > version) {
      LOG.debugf(
          "Skipping stale write for %s (v%d < v%d)",
          logFileLabel(file), version, currentCounter.get());
      return;
    }

    checkDiskSpace();
    if (lowDiskSpace) {
      if (attempt >= MAX_WRITE_ATTEMPTS) {
        writesFail.incrementAndGet();
        lastError = "low_disk_space";
        LOG.errorf(
            "Low disk space after %d attempts - dropping write for %s (v%d)",
            attempt, logFileLabel(file), version);
      } else {
        writesRetries.incrementAndGet();
        lastError = "low_disk_space_retry";
        LOG.warnf(
            "Low disk space on attempt %d for %s (v%d), retrying in %dms",
            attempt, logFileLabel(file), version, backoffMillis);
        scheduleRetry(file, data, version, attempt + 1, backoffMillis * 2);
      }
      return;
    }
    try {
      Path parent = file.getParent();
      if (parent != null) {
        Files.createDirectories(parent);
      }
      Path tmpDir = parent != null ? parent : dataDir;
      Path tmp = Files.createTempFile(tmpDir, file.getFileName().toString(), ".tmp");
      Object persistedData = data;
      long start = System.nanoTime();
      try {
        long bytes = writeJsonToTemp(tmp, persistedData, fsyncAsyncEnabled);
        moveWithFallback(tmp, file);
        long durationMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
        recordWriteSuccess(file, bytes, durationMs);
        LOG.infof(
            "Persisted %s at %s (v%d, bytes=%d, durationMs=%d)",
            logFileLabel(file), java.time.Instant.now(), version, bytes, durationMs);
        writesOk.incrementAndGet();
        lastError = null;
      } finally {
        try {
          Files.deleteIfExists(tmp);
        } catch (IOException ignore) {
          // ignore cleanup errors
        }
      }
    } catch (IOException e) {
      if (attempt >= MAX_WRITE_ATTEMPTS) {
        LOG.error("Failed to persist data to " + file, e);
        writesFail.incrementAndGet();
        lastError = e.getMessage();
      } else {
        LOG.warn(
            "Persistence attempt "
                + attempt
                + " failed for "
                + file
                + ", retrying in "
                + backoffMillis
                + "ms");
        writesRetries.incrementAndGet();
        // Important: Pass the ORIGINAL version to the retry so it remains verifiable
        // against current state
        scheduleRetry(file, data, version, attempt + 1, backoffMillis * 2);
      }
    }
  }

  private void writeSync(Path file, Object data) {
    checkDiskSpace();
    if (lowDiskSpace) {
      writesFail.incrementAndGet();
      lastError = "low_disk_space";
      throw new IllegalStateException("low_disk_space");
    }
    try {
      Path parent = file.getParent();
      if (parent != null) {
        Files.createDirectories(parent);
      }
      Path tmpDir = parent != null ? parent : dataDir;
      Path tmp = Files.createTempFile(tmpDir, file.getFileName().toString(), ".tmp");
      Object persistedData = data;
      long start = System.nanoTime();
      try {
        long bytes = writeJsonToTemp(tmp, persistedData, fsyncSyncEnabled);
        moveWithFallback(tmp, file);
        long durationMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
        recordWriteSuccess(file, bytes, durationMs);
        LOG.infof(
            "Persisted %s at %s (sync, bytes=%d, durationMs=%d)",
            logFileLabel(file), java.time.Instant.now(), bytes, durationMs);
        writesOk.incrementAndGet();
        lastError = null;
      } finally {
        try {
          Files.deleteIfExists(tmp);
        } catch (IOException ignore) {
          // ignore cleanup errors
        }
      }
    } catch (IOException e) {
      writesFail.incrementAndGet();
      lastError = e.getMessage();
      throw new IllegalStateException("failed_to_persist_data", e);
    }
  }

  private void scheduleRetry(
      Path file, Object data, long version, int nextAttempt, long backoffMillis) {
    scheduledRetries.incrementAndGet();
    try {
      retryScheduler.schedule(
          () -> {
            try {
              scheduleWriteAttempt(file, data, version, nextAttempt, backoffMillis);
            } finally {
              scheduledRetries.decrementAndGet();
            }
          },
          backoffMillis,
          TimeUnit.MILLISECONDS);
    } catch (RejectedExecutionException e) {
      scheduledRetries.decrementAndGet();
      queueDropped.incrementAndGet();
      lastError = "retry_scheduler_rejected";
      LOG.warnf("Persistence retry scheduler rejected write for %s", logFileLabel(file));
    }
  }

  private void dispatchDebouncedWrite(Path file, long version) {
    PendingWrite pending = pendingWrites.get(file);
    if (pending == null || pending.version != version) {
      return;
    }
    if (!pendingWrites.remove(file, pending)) {
      return;
    }
    ScheduledFuture<?> current = debounceFutures.get(file);
    if (current != null && (current.isDone() || current.isCancelled())) {
      debounceFutures.remove(file, current);
    }
    scheduleWriteAttempt(file, pending.data, pending.version, 1, INITIAL_RETRY_BACKOFF_MS);
  }

  private void cancelDebounceFuture(Path file) {
    ScheduledFuture<?> previousFuture = debounceFutures.remove(file);
    if (previousFuture != null && !previousFuture.isDone()) {
      previousFuture.cancel(false);
    }
  }

  private void flushDebouncedWritesNow() {
    if (pendingWrites.isEmpty()) {
      return;
    }
    for (Map.Entry<Path, PendingWrite> entry : pendingWrites.entrySet()) {
      Path file = entry.getKey();
      PendingWrite pending = entry.getValue();
      if (pending == null) {
        continue;
      }
      if (!pendingWrites.remove(file, pending)) {
        continue;
      }
      cancelDebounceFuture(file);
      scheduleWriteAttempt(file, pending.data, pending.version, 1, INITIAL_RETRY_BACKOFF_MS);
    }
  }

  private static void moveWithFallback(Path source, Path target) throws IOException {
    try {
      Files.move(
          source, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    } catch (AtomicMoveNotSupportedException e) {
      Files.move(source, target, StandardCopyOption.REPLACE_EXISTING);
    }
  }

  private long writeJsonToTemp(Path tmp, Object data, boolean fsync) throws IOException {
    byte[] payload = mapper.writeValueAsBytes(data);
    if (verifyJsonEnabled) {
      // Ensures we never persist invalid JSON even if the filesystem write succeeds.
      mapper.readTree(payload);
    }
    try (FileChannel channel =
        FileChannel.open(tmp, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING)) {
      channel.write(ByteBuffer.wrap(payload));
      if (fsync) {
        channel.force(true);
      }
    }
    return payload.length;
  }

  private void recordWriteSuccess(Path file, long bytes, long durationMs) {
    lastWriteFile = file.getFileName() == null ? file.toString() : file.getFileName().toString();
    lastWriteAtMillis.set(System.currentTimeMillis());
    lastWriteDurationMs.set(Math.max(0L, durationMs));
    lastWriteBytes.set(bytes);
  }

  private static class QueueItem implements Runnable {
    final Runnable task;
    final long enqueued;

    QueueItem(Runnable task) {
      this.task = task;
      this.enqueued = System.currentTimeMillis();
    }

    @Override
    public void run() {
      task.run();
    }
  }

  private static final class PendingWrite {
    final Object data;
    final long version;

    private PendingWrite(Object data, long version) {
      this.data = data;
      this.version = version;
    }
  }

  /**
   * Generic backup method for any file type. Creates time-stamped backups with debouncing and
   * automatic pruning.
   *
   * @param type Backup type identifier (e.g., "events", "speakers")
   * @param sourceFile File to backup
   * @param backupsDir Directory for backups
   * @param enabled Whether backups are enabled for this type
   */
  private void maybeBackup(String type, Path sourceFile, Path backupsDir, boolean enabled) {
    if (!universalBackupsEnabled || !enabled || !Files.exists(sourceFile)) {
      return;
    }

    long now = System.currentTimeMillis();
    AtomicLong lastBackup = lastBackupTimes.computeIfAbsent(type, k -> new AtomicLong(0));
    long previous = lastBackup.get();

    // Debounce: respect minimum interval
    if (previous > 0 && (now - previous) < universalBackupsMinIntervalMs) {
      return;
    }

    // CAS to prevent concurrent backups
    if (!lastBackup.compareAndSet(previous, now)) {
      return;
    }

    try {
      Files.createDirectories(backupsDir);
      String timestamp = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss").format(LocalDateTime.now());
      String random = String.format("%03d", ThreadLocalRandom.current().nextInt(1000));
      String filename = type + "-" + timestamp + "-" + random + ".json";
      Path backup = backupsDir.resolve(filename);

      Files.copy(sourceFile, backup, StandardCopyOption.REPLACE_EXISTING);

      pruneOldBackups(backupsDir, universalBackupsMaxFiles);

      LOG.infof("Backed up %s", type);

    } catch (IOException e) {
      LOG.warnf(e, "Failed to backup %s", type);
      lastBackup.compareAndSet(now, previous); // Revert timestamp on failure
    }
  }

  /**
   * Generic backup pruning. Keeps last N files sorted by filename (timestamp-based).
   *
   * @param backupsDir Directory containing backups
   * @param maxFiles Maximum number of backups to keep
   */
  private void pruneOldBackups(Path backupsDir, int maxFiles) {
    int keep = Math.max(1, maxFiles);
    try (var stream = Files.list(backupsDir)) {
      var backups =
          stream
              .filter(Files::isRegularFile)
              .filter(p -> p.getFileName().toString().endsWith(".json"))
              .sorted((a, b) -> b.getFileName().toString().compareTo(a.getFileName().toString()))
              .toList();

      for (int i = keep; i < backups.size(); i++) {
        Files.deleteIfExists(backups.get(i));
      }
    } catch (IOException e) {
      LOG.warnf(e, "Failed to prune old backups");
    }
  }

  private long fileSize(Path file) {
    try {
      if (!Files.exists(file)) {
        return -1L;
      }
      return Files.size(file);
    } catch (IOException e) {
      return -1L;
    }
  }

  private long fileLastModifiedMillis(Path file) {
    try {
      if (!Files.exists(file)) {
        return -1L;
      }
      return Files.getLastModifiedTime(file).toMillis();
    } catch (IOException e) {
      return -1L;
    }
  }

  private <T> Map<String, T> read(Path file, TypeReference<Map<String, T>> type) {
    if (!Files.exists(file)) {
      LOG.infof("No persistence file %s found - starting empty", logFileLabel(file));
      return new ConcurrentHashMap<>();
    }
    try {
      Map<String, T> data = mapper.readValue(file.toFile(), type);
      LOG.infof("Loaded %d entries from %s", data.size(), logFileLabel(file));
      return new ConcurrentHashMap<>(data);
    } catch (IOException e) {
      LOG.errorf(e, "Failed to read %s", logFileLabel(file));
      return new ConcurrentHashMap<>();
    }
  }

  String logFileLabel(Path file) {
    if (file == null) {
      return "unknown-file";
    }
    if (file.equals(profilesFile)) {
      return "user-profiles.json";
    }
    if (file.equals(systemErrorsFile)) {
      return "system-errors.json";
    }
    if (file.equals(economyStateFile)) {
      return "economy-state.json";
    }
    if (file.equals(challengeStateFile)) {
      return "challenge-state.json";
    }
    if (file.equals(reputationStateFile)) {
      return "reputation-state.json";
    }
    if (file.equals(reputationGaObservationJournalFile)) {
      return "reputation-ga-observation-journal.json";
    }
    if (file.equals(communitySubmissionsFile)) {
      return "community-submissions.json";
    }
    if (file.equals(communityLightningStateFile)) {
      return "community-lightning-state.json";
    }
    return "data-file";
  }

  private void checkDiskSpace() {
    File f = dataDir.toFile();
    long free = f.getUsableSpace();
    lowDiskSpace = free < MIN_FREE_BYTES;
  }

  /** Blocks until all queued persistence tasks are finished. */
  public void flush() {
    if (executor == null || retryScheduler == null) {
      return;
    }
    flushDebouncedWritesNow();
    long deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(FLUSH_TIMEOUT_MS);
    while (System.nanoTime() < deadlineNanos) {
      if (executor.isShutdown()) {
        return;
      }
      try {
        Future<?> f = executor.submit(() -> {});
        f.get(2, TimeUnit.SECONDS);
      } catch (RejectedExecutionException ignored) {
        return;
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        return;
      } catch (ExecutionException | TimeoutException ignored) {
        // keep trying until deadline
      }

      if (pendingWrites.isEmpty()
          && queue.isEmpty()
          && executor.getActiveCount() == 0
          && scheduledRetries.get() == 0) {
        return;
      }

      try {
        Thread.sleep(25);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        return;
      }
    }
    LOG.warnf(
        "persistence_flush_timeout pendingWrites=%d depth=%d active=%d pendingRetries=%d",
        pendingWrites.size(), queue.size(), executor.getActiveCount(), scheduledRetries.get());
  }
}
