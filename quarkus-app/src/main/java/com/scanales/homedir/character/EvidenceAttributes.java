package com.scanales.homedir.character;

import java.util.List;
import java.util.Locale;
import java.util.Objects;

/**
 * Facts the ruleset reads from an evidence item (ruleset section 1.1).
 *
 * @param language the repository's primary language, or {@code null} when the source reports none
 * @param topics repository topics, lowercased, deduplicated and sorted
 * @param size additions plus deletions, only for {@code pr_merged}
 * @param stargazers distinct stargazer count, only for {@code repo_maintained}
 */
public record EvidenceAttributes(
    String language, List<String> topics, Integer size, Integer stargazers) {

  public static final EvidenceAttributes NONE = new EvidenceAttributes(null, List.of(), null, null);

  public EvidenceAttributes {
    language = language == null || language.isBlank() ? null : language.trim();
    topics =
        topics == null
            ? List.of()
            : topics.stream()
                .filter(Objects::nonNull)
                .map(t -> t.trim().toLowerCase(Locale.ROOT))
                .filter(t -> !t.isEmpty())
                .distinct()
                .sorted()
                .toList();
    if (size != null && size < 0) {
      throw new IllegalArgumentException("size must not be negative");
    }
    if (stargazers != null && stargazers < 0) {
      throw new IllegalArgumentException("stargazers must not be negative");
    }
  }
}
