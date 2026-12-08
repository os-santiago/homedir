package com.scanales.homedir.character;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;
import java.util.Locale;

/**
 * Kinds of verifiable evidence defined by the character ruleset (sections 1.1 and 1.2).
 *
 * <p>The wire form is the lowercase ruleset identifier ({@code pr_merged}, ...), so persisted
 * ledgers and provenance read exactly like the public ruleset.
 */
public enum EvidenceKind {
  PR_MERGED("pr_merged"),
  REVIEW_SUBMITTED("review_submitted"),
  ISSUE_RESOLVED("issue_resolved"),
  RELEASE_PUBLISHED("release_published"),
  REPO_MAINTAINED("repo_maintained"),
  CERTIFICATION("certification");

  private final String code;

  EvidenceKind(String code) {
    this.code = code;
  }

  @JsonValue
  public String code() {
    return code;
  }

  @JsonCreator
  public static EvidenceKind fromCode(String value) {
    if (value == null) {
      throw new IllegalArgumentException("evidence kind is required");
    }
    String normalized = value.trim().toLowerCase(Locale.ROOT);
    for (EvidenceKind kind : values()) {
      if (kind.code.equals(normalized) || kind.name().equalsIgnoreCase(normalized)) {
        return kind;
      }
    }
    throw new IllegalArgumentException("unknown evidence kind: " + value);
  }
}
