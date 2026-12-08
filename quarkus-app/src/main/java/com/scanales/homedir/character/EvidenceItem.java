package com.scanales.homedir.character;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Objects;

/**
 * One verifiable fact about a user's work, as recorded in the evidence ledger.
 *
 * <p>Items are immutable and unique by {@code (source, externalId)} (ruleset section 1.1). Build
 * new items with {@link #create}, which computes {@link #contentHash()}; the canonical constructor
 * exists for deserialization and keeps the stored hash.
 *
 * @param userId the Homedir user the evidence belongs to
 * @param source the {@link EvidenceSource#id()} that produced it, for example {@code github}
 * @param kind the ruleset evidence kind
 * @param externalId stable id of the fact inside its source, unique per source
 * @param url public URL of the fact, shown in "explain" views
 * @param subject what the fact is about, for example the repository {@code owner/name}
 * @param parentExternalId the {@code externalId} of the item this one is attached to, for example
 *     the PR a review belongs to; {@code null} when not applicable
 * @param occurredAt when the fact happened at the source
 * @param observedAt when the server observed it
 * @param attributes facts the ruleset reads (language, topics, size, stargazers)
 * @param verification how the fact was verified
 * @param eligibility whether it counts, with the reason when it does not
 * @param contentHash SHA-256 over the fact fields, excluding observation and verification times, so
 *     re-observing the same fact yields the same hash
 */
public record EvidenceItem(
    String userId,
    String source,
    EvidenceKind kind,
    String externalId,
    String url,
    String subject,
    String parentExternalId,
    Instant occurredAt,
    Instant observedAt,
    EvidenceAttributes attributes,
    Verification verification,
    Eligibility eligibility,
    String contentHash) {

  public EvidenceItem {
    requireText(userId, "userId");
    requireText(source, "source");
    Objects.requireNonNull(kind, "kind");
    requireText(externalId, "externalId");
    Objects.requireNonNull(occurredAt, "occurredAt");
    Objects.requireNonNull(observedAt, "observedAt");
    Objects.requireNonNull(verification, "verification");
    Objects.requireNonNull(eligibility, "eligibility");
    attributes = attributes == null ? EvidenceAttributes.NONE : attributes;
    if (contentHash == null || contentHash.isBlank()) {
      contentHash =
          computeHash(
              userId,
              source,
              kind,
              externalId,
              url,
              subject,
              parentExternalId,
              occurredAt,
              attributes,
              eligibility);
    }
  }

  /** Builds an item and computes its content hash. */
  public static EvidenceItem create(
      String userId,
      String source,
      EvidenceKind kind,
      String externalId,
      String url,
      String subject,
      String parentExternalId,
      Instant occurredAt,
      Instant observedAt,
      EvidenceAttributes attributes,
      Verification verification,
      Eligibility eligibility) {
    return new EvidenceItem(
        userId,
        source,
        kind,
        externalId,
        url,
        subject,
        parentExternalId,
        occurredAt,
        observedAt,
        attributes,
        verification,
        eligibility,
        null);
  }

  /** The ledger identity of this item: {@code (source, externalId)}. */
  public EvidenceKey key() {
    return new EvidenceKey(source, externalId);
  }

  /** Identity of an evidence item inside a user's ledger. */
  public record EvidenceKey(String source, String externalId) {}

  private static String computeHash(
      String userId,
      String source,
      EvidenceKind kind,
      String externalId,
      String url,
      String subject,
      String parentExternalId,
      Instant occurredAt,
      EvidenceAttributes attributes,
      Eligibility eligibility) {
    StringBuilder canonical = new StringBuilder(256);
    append(canonical, "userId", userId);
    append(canonical, "source", source);
    append(canonical, "kind", kind.code());
    append(canonical, "externalId", externalId);
    append(canonical, "url", url);
    append(canonical, "subject", subject);
    append(canonical, "parentExternalId", parentExternalId);
    append(canonical, "occurredAt", occurredAt.toString());
    append(canonical, "language", attributes.language());
    append(canonical, "topics", String.join(",", attributes.topics()));
    append(canonical, "size", attributes.size() == null ? null : attributes.size().toString());
    append(
        canonical,
        "stargazers",
        attributes.stargazers() == null ? null : attributes.stargazers().toString());
    append(canonical, "eligibility", eligibility.label());
    try {
      MessageDigest digest = MessageDigest.getInstance("SHA-256");
      byte[] hash = digest.digest(canonical.toString().getBytes(StandardCharsets.UTF_8));
      return "sha256:" + HexFormat.of().formatHex(hash);
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("SHA-256 is not available", e);
    }
  }

  private static void append(StringBuilder out, String name, String value) {
    // Length-prefixed fields keep the encoding unambiguous whatever the values contain.
    out.append(name).append('=');
    if (value == null) {
      out.append("-1:");
    } else {
      out.append(value.length()).append(':').append(value);
    }
    out.append('\n');
  }

  private static void requireText(String value, String name) {
    if (value == null || value.isBlank()) {
      throw new IllegalArgumentException(name + " is required");
    }
  }
}
