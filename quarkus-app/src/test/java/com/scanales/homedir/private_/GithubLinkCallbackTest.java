package com.scanales.homedir.private_;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

/** The GitHub OAuth callback follows the configured public URL on any host. */
class GithubLinkCallbackTest {

  private static String callbackFor(String publicUrl) {
    GithubLinkService service = new GithubLinkService();
    service.publicUrl = publicUrl;
    return service.canonicalCallback();
  }

  @Test
  void usesConfiguredHost() {
    assertEquals(
        "https://cert.example.test/auth/github/callback", callbackFor("https://cert.example.test"));
  }

  @Test
  void stripsTrailingSlashes() {
    assertEquals(
        "http://localhost:8080/auth/github/callback", callbackFor("http://localhost:8080//"));
  }

  @Test
  void fallsBackToLocalhostWhenBlank() {
    assertEquals("http://localhost:8080/auth/github/callback", callbackFor("  "));
    assertEquals("http://localhost:8080/auth/github/callback", callbackFor(null));
  }
}
