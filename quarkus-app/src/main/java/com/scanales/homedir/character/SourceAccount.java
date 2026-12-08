package com.scanales.homedir.character;

import java.util.Locale;

/**
 * A Homedir user's linked account on an evidence source. Linking proves control of the identity;
 * the source's own data proves the facts (ADR principle 2).
 *
 * @param userId the Homedir user key the evidence is recorded for
 * @param login the account login on the source, compared case-insensitively
 * @param accountId the source's stable numeric or opaque account id, preferred over the login
 *     because logins can be renamed; {@code null} when unknown
 */
public record SourceAccount(String userId, String login, String accountId) {

  public SourceAccount {
    if (userId == null || userId.isBlank()) {
      throw new IllegalArgumentException("userId is required");
    }
    if (login == null || login.isBlank()) {
      throw new IllegalArgumentException("login is required");
    }
    login = login.trim();
    accountId = accountId == null || accountId.isBlank() ? null : accountId.trim();
  }

  /**
   * True when an actor reported by the source is this account. The stable id decides when both
   * sides have one; otherwise the login is compared case-insensitively.
   */
  public boolean matches(String otherLogin, String otherAccountId) {
    if (accountId != null && otherAccountId != null && !otherAccountId.isBlank()) {
      return accountId.equals(otherAccountId.trim());
    }
    return otherLogin != null
        && login.toLowerCase(Locale.ROOT).equals(otherLogin.trim().toLowerCase(Locale.ROOT));
  }
}
