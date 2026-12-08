package com.scanales.homedir.character;

import java.time.Instant;

/**
 * Service provider interface for a platform that yields verifiable evidence (GitHub first, then
 * verifiable credentials and other forges).
 *
 * <p>An adapter turns the raw data it was handed into {@link EvidenceItem}s and decides
 * eligibility, because eligibility depends on source facts such as who merged a PR or whether a
 * repository is a fork (ruleset section 1.1). Adapters are pure: they perform no I/O, so fetching
 * (live or from fixtures) stays outside and the mapping is deterministic and testable offline.
 *
 * @param <R> the raw data type the adapter understands
 */
public interface EvidenceSource<R> {

  /** Stable source id recorded on every item, for example {@code github}. */
  String id();

  /**
   * Maps raw source data to evidence for one linked account.
   *
   * @param account the user's linked account on this source
   * @param raw raw data fetched from the source
   * @param observedAt the observation time stamped on every item
   * @return eligible and ineligible items to record, plus the records that were skipped
   */
  EvidenceBatch toEvidence(SourceAccount account, R raw, Instant observedAt);
}
