package com.scanales.homedir.character;

/**
 * Reason codes for evidence that is recorded but does not count (ruleset sections 1.1 and 3).
 *
 * <p>The code is what provenance shows as {@code ineligible:<code>} (ruleset section 8). Codes are
 * part of the public ruleset contract: never rename one, add a new code instead.
 */
public enum IneligibilityReason {
  /** {@code pr_merged}: the user merged their own PR in a repository they own. */
  SELF_MERGED_OWN_REPO("self-merged-own-repo"),
  /** {@code pr_merged} or {@code repo_maintained}: the repository is a fork owned by the user. */
  FORK_OWNED_BY_USER("fork-owned-by-user"),
  /** Any kind: the authoring account is a bot. */
  BOT_AUTHOR("bot-author"),
  /** {@code pr_merged}: additions plus deletions is zero. */
  ZERO_LINE_CHANGE("zero-line-change"),
  /** {@code review_submitted}: a review on the user's own PR. */
  OWN_PR_REVIEW("own-pr-review"),
  /** {@code review_submitted}: a {@code COMMENTED} review with fewer than 20 characters. */
  EMPTY_REVIEW("empty-review"),
  /** {@code review_submitted}: the review was dismissed, so its state is not a counted one. */
  DISMISSED_REVIEW("dismissed-review"),
  /** {@code issue_resolved}: the issue is in a repository the user owns. */
  OWN_REPO_ISSUE("own-repo-issue"),
  /** {@code issue_resolved}: closed as {@code not_planned}. */
  NOT_PLANNED("not-planned"),
  /** {@code issue_resolved}: closed as {@code duplicate}. */
  DUPLICATE_ISSUE("duplicate"),
  /** {@code issue_resolved}: closed without the {@code completed} reason. */
  NOT_COMPLETED("not-completed"),
  /** {@code release_published}: a pre-release. */
  PRERELEASE("prerelease"),
  /** {@code release_published}: another release of the same repository counted within 7 days. */
  RELEASE_RATE_LIMITED("release-rate-limited"),
  /**
   * {@code release_published}: the repository has no external contributor and fewer than 5
   * stargazers.
   */
  REPO_BELOW_RELEASE_THRESHOLD("repo-below-release-threshold"),
  /** {@code repo_maintained}: no merged PR from another account. */
  NO_EXTERNAL_CONTRIBUTORS("no-external-contributors");

  private final String code;

  IneligibilityReason(String code) {
    this.code = code;
  }

  public String code() {
    return code;
  }
}
