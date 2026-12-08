package com.scanales.homedir.character;

/**
 * Whether an evidence item counts under the ruleset. Ineligible items are still recorded so the
 * user can see why something did not count (ruleset section 3).
 *
 * @param eligible true when the item counts
 * @param reason the {@link IneligibilityReason#code()} when not eligible, otherwise {@code null}.
 *     Kept as a string so ledgers written under a later ruleset stay readable.
 */
public record Eligibility(boolean eligible, String reason) {

  private static final Eligibility ELIGIBLE = new Eligibility(true, null);

  public Eligibility {
    if (eligible && reason != null) {
      throw new IllegalArgumentException("an eligible item has no reason");
    }
    if (!eligible && (reason == null || reason.isBlank())) {
      throw new IllegalArgumentException("an ineligible item needs a reason");
    }
  }

  public static Eligibility ofEligible() {
    return ELIGIBLE;
  }

  public static Eligibility ineligible(IneligibilityReason reason) {
    return new Eligibility(false, reason.code());
  }

  /** The status label used in provenance (ruleset section 8) before caps are applied. */
  public String label() {
    return eligible ? "eligible" : "ineligible:" + reason;
  }
}
