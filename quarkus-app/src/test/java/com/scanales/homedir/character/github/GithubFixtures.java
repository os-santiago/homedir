package com.scanales.homedir.character.github;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.scanales.homedir.character.SourceAccount;
import com.scanales.homedir.character.github.GithubSnapshot.GithubRepository;
import com.scanales.homedir.character.github.GithubSnapshot.GithubReviewThread;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.List;

/**
 * Loads the recorded GitHub API fixtures under {@code src/test/resources/fixtures/github/}. Each
 * file holds a documented GitHub response shape:
 *
 * <ul>
 *   <li>{@code user.json}: {@code GET /user} for the linked account ({@code octocat})
 *   <li>{@code repos.json}: repository objects, as {@code GET /repos/{owner}/{repo}} returns them
 *   <li>{@code pulls.json}: PR objects, as {@code GET /repos/{owner}/{repo}/pulls/{number}}
 *   <li>{@code reviews/{owner}/{repo}/{number}.json}: {@code GET .../pulls/{number}/reviews}
 *   <li>{@code search-issues.json}: {@code GET /search/issues?q=author:octocat type:issue}
 *   <li>{@code releases/{owner}/{repo}.json}: {@code GET /repos/{owner}/{repo}/releases}
 *   <li>{@code merged-pulls/{owner}/{repo}.json}: {@code GET /search/issues?q=repo:{owner}/{repo}
 *       is:pr is:merged}
 * </ul>
 */
final class GithubFixtures {

  static final String USER_ID = "octocat@example.com";
  private static final String ROOT = "/fixtures/github/";
  private static final ObjectMapper MAPPER = new ObjectMapper();

  private GithubFixtures() {}

  static SourceAccount octocat() {
    JsonNode user = read("user.json");
    return new SourceAccount(USER_ID, user.get("login").asText(), user.get("id").asText());
  }

  static GithubSnapshot snapshot() {
    List<GithubRepository> repositories = new ArrayList<>();
    for (JsonNode repo : read("repos.json")) {
      String fullName = repo.get("full_name").asText();
      JsonNode releases = readOptional("releases/" + fullName + ".json");
      List<JsonNode> releaseList = new ArrayList<>();
      if (releases != null) {
        releases.forEach(releaseList::add);
      }
      repositories.add(
          new GithubRepository(
              repo, readOptional("merged-pulls/" + fullName + ".json"), releaseList));
    }

    List<JsonNode> pulls = new ArrayList<>();
    read("pulls.json").forEach(pulls::add);

    List<GithubReviewThread> threads = new ArrayList<>();
    for (JsonNode pull : pulls) {
      String path =
          "reviews/"
              + pull.path("base").path("repo").get("full_name").asText()
              + "/"
              + pull.get("number").asText()
              + ".json";
      JsonNode reviews = readOptional(path);
      if (reviews != null) {
        List<JsonNode> reviewList = new ArrayList<>();
        reviews.forEach(reviewList::add);
        threads.add(new GithubReviewThread(pull, reviewList));
      }
    }

    List<JsonNode> issues = new ArrayList<>();
    read("search-issues.json").path("items").forEach(issues::add);
    return new GithubSnapshot(repositories, pulls, threads, issues);
  }

  static JsonNode read(String path) {
    JsonNode node = readOptional(path);
    if (node == null) {
      throw new IllegalStateException("missing fixture " + path);
    }
    return node;
  }

  private static JsonNode readOptional(String path) {
    try (InputStream in = GithubFixtures.class.getResourceAsStream(ROOT + path)) {
      return in == null ? null : MAPPER.readTree(in);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }
}
