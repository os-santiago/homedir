package com.scanales.homedir.character.github;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.List;
import java.util.Objects;

/**
 * Raw GitHub data for one linked account, in the shapes the GitHub REST and Search APIs return.
 * Fetching it (live in #1617, or from recorded fixtures) is outside this module.
 *
 * @param repositories repositories with their context: repositories the user owns (candidates for
 *     {@code repo_maintained}), repositories whose releases should be examined, and repositories
 *     referenced by issues, whose language and topics enrich the evidence
 * @param pulls PR objects as returned by {@code GET /repos/{owner}/{repo}/pulls/{number}}; the
 *     detail shape is needed because only it carries {@code additions}, {@code deletions} and
 *     {@code merged_by}
 * @param reviewThreads PRs with the reviews returned by {@code GET
 *     /repos/{owner}/{repo}/pulls/{number}/reviews}
 * @param issues issue objects as returned by {@code GET /repos/{owner}/{repo}/issues/{number}} or
 *     as items of {@code GET /search/issues}
 */
public record GithubSnapshot(
    List<GithubRepository> repositories,
    List<JsonNode> pulls,
    List<GithubReviewThread> reviewThreads,
    List<JsonNode> issues) {

  public GithubSnapshot {
    repositories = repositories == null ? List.of() : List.copyOf(repositories);
    pulls = copy(pulls);
    reviewThreads = reviewThreads == null ? List.of() : List.copyOf(reviewThreads);
    issues = copy(issues);
  }

  static List<JsonNode> copy(List<JsonNode> nodes) {
    return nodes == null
        ? List.of()
        : nodes.stream().filter(Objects::nonNull).<JsonNode>map(JsonNode::deepCopy).toList();
  }

  /**
   * A repository and the context the ruleset needs about it.
   *
   * @param repo the object returned by {@code GET /repos/{owner}/{repo}}
   * @param mergedPullsSearch the response of {@code GET /search/issues} for merged PRs in this
   *     repository ({@code repo:owner/name is:pr is:merged}); its distinct non-bot authors other
   *     than the user are the external contributors. {@code null} means none are known.
   * @param releases the objects returned by {@code GET /repos/{owner}/{repo}/releases}. The list
   *     must cover at least the 7 days before every new release, so the per-repository release rate
   *     limit can be applied.
   */
  public record GithubRepository(
      JsonNode repo, JsonNode mergedPullsSearch, List<JsonNode> releases) {

    public GithubRepository {
      Objects.requireNonNull(repo, "repo");
      repo = repo.deepCopy();
      mergedPullsSearch = mergedPullsSearch == null ? null : mergedPullsSearch.deepCopy();
      releases = copy(releases);
    }
  }

  /**
   * A PR and its reviews.
   *
   * @param pull the PR object, needed for its author and base repository
   * @param reviews the review objects for that PR
   */
  public record GithubReviewThread(JsonNode pull, List<JsonNode> reviews) {

    public GithubReviewThread {
      Objects.requireNonNull(pull, "pull");
      pull = pull.deepCopy();
      reviews = copy(reviews);
    }
  }
}
