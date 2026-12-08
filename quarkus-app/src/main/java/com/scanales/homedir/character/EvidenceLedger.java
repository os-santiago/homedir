package com.scanales.homedir.character;

import com.scanales.homedir.character.EvidenceItem.EvidenceKey;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;
import org.eclipse.microprofile.config.inject.ConfigProperty;

/**
 * Append-only, per-user evidence ledger (ADR "Domain model", ruleset sections 1.1 and 3).
 *
 * <ul>
 *   <li>Idempotent: an item is unique by {@code (source, externalId)}; importing it again changes
 *       nothing, even when it was re-observed later.
 *   <li>At most one eligible {@code review_submitted} per PR per user: a further eligible review of
 *       the same PR is not recorded. Ineligible reviews are recorded so the user can see why they
 *       did not count.
 *   <li>Items are never edited. The only removal is {@link #removeSource}, for unlinking a source
 *       and opting out (ADR principle 6).
 * </ul>
 *
 * <p>Concurrency: every read-modify-write of one user's ledger runs under that user's lock. The new
 * immutable list is written to disk first and published to the cache only after the write
 * succeeded, so readers never see state that is not persisted and a failed write changes nothing.
 * Items are immutable records, so callers and the writer never share mutable state. Writes are
 * synchronous on the calling thread; callers are background jobs, not request threads.
 */
@Singleton
public class EvidenceLedger {

  private final EvidenceStore store;
  private final Map<String, ReentrantLock> locks = new ConcurrentHashMap<>();
  private final Map<String, List<EvidenceItem>> cache = new ConcurrentHashMap<>();

  @Inject
  public EvidenceLedger(
      @ConfigProperty(name = "homedir.data.dir", defaultValue = "data") String dataDir) {
    this(Path.of(dataDir));
  }

  public EvidenceLedger(Path dataDir) {
    this.store = new EvidenceStore(dataDir);
  }

  /**
   * Appends items to a user's ledger.
   *
   * @param userId the ledger owner; every item must belong to this user
   * @param items items to append, in order
   * @return what was appended and what was ignored
   * @throws UncheckedIOException when the ledger cannot be persisted; nothing is changed then
   */
  public AppendResult append(String userId, Collection<EvidenceItem> items) {
    requireUser(userId);
    Objects.requireNonNull(items, "items");
    for (EvidenceItem item : items) {
      Objects.requireNonNull(item, "item");
      if (!userId.equals(item.userId())) {
        throw new IllegalArgumentException(
            "evidence item " + item.key() + " belongs to another user");
      }
    }
    ReentrantLock lock = lockFor(userId);
    lock.lock();
    try {
      List<EvidenceItem> current = load(userId);
      Set<EvidenceKey> keys = new HashSet<>();
      Set<EvidenceKey> reviewedPulls = new HashSet<>();
      for (EvidenceItem existing : current) {
        keys.add(existing.key());
        countedReviewParent(existing).ifPresent(reviewedPulls::add);
      }
      List<EvidenceItem> next = new ArrayList<>(current);
      int appended = 0;
      int duplicates = 0;
      int extraReviews = 0;
      for (EvidenceItem item : items) {
        if (!keys.add(item.key())) {
          duplicates++;
          continue;
        }
        Optional<EvidenceKey> reviewParent = countedReviewParent(item);
        if (reviewParent.isPresent() && !reviewedPulls.add(reviewParent.get())) {
          // Not recorded at all, so the key stays free and re-import stays a no-op.
          keys.remove(item.key());
          extraReviews++;
          continue;
        }
        next.add(item);
        appended++;
      }
      if (appended > 0) {
        persist(userId, List.copyOf(next));
      }
      return new AppendResult(appended, duplicates, extraReviews);
    } finally {
      lock.unlock();
    }
  }

  /** All items of a user's ledger in append order; an immutable snapshot. */
  public List<EvidenceItem> items(String userId) {
    requireUser(userId);
    List<EvidenceItem> cached = cache.get(userId);
    if (cached != null) {
      return cached;
    }
    ReentrantLock lock = lockFor(userId);
    lock.lock();
    try {
      return load(userId);
    } finally {
      lock.unlock();
    }
  }

  /**
   * Removes every item a source contributed to a user's ledger, for unlinking and opt-out.
   *
   * @return the number of items removed
   */
  public int removeSource(String userId, String source) {
    requireUser(userId);
    if (source == null || source.isBlank()) {
      throw new IllegalArgumentException("source is required");
    }
    ReentrantLock lock = lockFor(userId);
    lock.lock();
    try {
      List<EvidenceItem> current = load(userId);
      List<EvidenceItem> kept =
          current.stream().filter(item -> !source.equals(item.source())).toList();
      int removed = current.size() - kept.size();
      if (removed > 0) {
        persist(userId, kept);
      }
      return removed;
    } finally {
      lock.unlock();
    }
  }

  /** Must be called with the user's lock held. */
  private List<EvidenceItem> load(String userId) {
    List<EvidenceItem> cached = cache.get(userId);
    if (cached != null) {
      return cached;
    }
    List<EvidenceItem> loaded =
        store.read(userId).stream().filter(item -> userId.equals(item.userId())).toList();
    cache.put(userId, loaded);
    return loaded;
  }

  /** Must be called with the user's lock held; {@code items} must be immutable. */
  private void persist(String userId, List<EvidenceItem> items) {
    try {
      store.write(userId, items);
    } catch (IOException e) {
      throw new UncheckedIOException("Cannot persist evidence ledger", e);
    }
    cache.put(userId, items);
  }

  private static Optional<EvidenceKey> countedReviewParent(EvidenceItem item) {
    if (item.kind() == EvidenceKind.REVIEW_SUBMITTED
        && item.eligibility().eligible()
        && item.parentExternalId() != null) {
      return Optional.of(new EvidenceKey(item.source(), item.parentExternalId()));
    }
    return Optional.empty();
  }

  private ReentrantLock lockFor(String userId) {
    return locks.computeIfAbsent(userId, ignored -> new ReentrantLock());
  }

  private static void requireUser(String userId) {
    if (userId == null || userId.isBlank()) {
      throw new IllegalArgumentException("userId is required");
    }
  }

  /**
   * Outcome of an append.
   *
   * @param appended items newly recorded
   * @param duplicates items already in the ledger by {@code (source, externalId)}
   * @param extraReviews eligible reviews not recorded because the PR already has one
   */
  public record AppendResult(int appended, int duplicates, int extraReviews) {}
}
