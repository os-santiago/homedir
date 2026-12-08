package com.scanales.homedir.character;

import java.util.List;

/**
 * The result of mapping raw source data to evidence.
 *
 * @param items evidence to record, eligible or ineligible with a reason (ruleset section 3)
 * @param skipped raw records that are not evidence of this user's work, or not yet final, and are
 *     therefore not recorded at all. Recording a transient state such as an unmerged PR would
 *     freeze it, because the ledger is append-only and deduplicated by {@code (source,
 *     externalId)}.
 */
public record EvidenceBatch(List<EvidenceItem> items, List<Skipped> skipped) {

  public EvidenceBatch {
    items = items == null ? List.of() : List.copyOf(items);
    skipped = skipped == null ? List.of() : List.copyOf(skipped);
  }

  /**
   * A raw record that produced no evidence.
   *
   * @param kind the evidence kind the record was examined for
   * @param externalId the source id of the record
   * @param reason why it was skipped, for example {@code not-merged}
   */
  public record Skipped(EvidenceKind kind, String externalId, String reason) {}
}
