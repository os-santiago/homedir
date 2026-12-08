package com.scanales.homedir.character;

import java.time.Instant;
import java.util.Objects;

/**
 * How an evidence item was verified (ADR principle 2): the server fetched it from the source
 * through a linked account, or checked an issuer signature.
 *
 * @param method {@link #METHOD_OAUTH_LINKED_API} or {@link #METHOD_ISSUER_SIGNED_CREDENTIAL}
 * @param issuer the authority that vouches for the fact, for example {@code api.github.com}
 * @param verifiedAt when the server verified it
 */
public record Verification(String method, String issuer, Instant verifiedAt) {

  public static final String METHOD_OAUTH_LINKED_API = "oauth-linked-api";
  public static final String METHOD_ISSUER_SIGNED_CREDENTIAL = "issuer-signed-credential";

  public Verification {
    requireText(method, "method");
    requireText(issuer, "issuer");
    Objects.requireNonNull(verifiedAt, "verifiedAt");
  }

  private static void requireText(String value, String name) {
    if (value == null || value.isBlank()) {
      throw new IllegalArgumentException(name + " is required");
    }
  }
}
