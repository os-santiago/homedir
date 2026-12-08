package com.scanales.homedir.character;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * File store for evidence ledgers: one JSON file per user at {@code
 * <data-dir>/character/evidence-<safe-user-key>.json}, written with write-then-rename so a crash
 * never leaves a half-written ledger.
 *
 * <p>This is the minimal store the character module uses until the generic {@code SnapshotStore}
 * (#1597) lands. It is not thread-safe per user by itself; {@link EvidenceLedger} serializes all
 * access to one user's file under that user's lock.
 */
final class EvidenceStore {

  static final int SCHEMA_VERSION = 1;
  private static final Logger LOG = Logger.getLogger(EvidenceStore.class.getName());
  private static final int MAX_READABLE_KEY_LENGTH = 48;

  private final Path directory;
  private final ObjectMapper mapper;

  EvidenceStore(Path dataDir) {
    this.directory = Objects.requireNonNull(dataDir, "dataDir").resolve("character");
    this.mapper =
        new ObjectMapper()
            .registerModule(new JavaTimeModule())
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)
            // Tolerate fields written by a newer version so a rollback can still read ledgers.
            .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);
  }

  Path directory() {
    return directory;
  }

  Path fileFor(String userId) {
    return directory.resolve("evidence-" + safeUserKey(userId) + ".json");
  }

  /**
   * Reads a user's ledger. A missing file is an empty ledger. An unreadable file is moved aside and
   * treated as empty, because evidence can always be fetched again from its source.
   */
  List<EvidenceItem> read(String userId) {
    Path file = fileFor(userId);
    if (!Files.exists(file)) {
      return List.of();
    }
    try {
      LedgerFile ledger = mapper.readValue(file.toFile(), LedgerFile.class);
      return ledger.items() == null ? List.of() : List.copyOf(ledger.items());
    } catch (IOException | RuntimeException e) {
      Path quarantine =
          file.resolveSibling(file.getFileName() + ".corrupt-" + Instant.now().toEpochMilli());
      LOG.log(
          Level.WARNING,
          "Unreadable evidence ledger moved aside to " + quarantine.getFileName(),
          e);
      try {
        Files.move(file, quarantine, StandardCopyOption.REPLACE_EXISTING);
      } catch (IOException moveError) {
        throw new IllegalStateException("Cannot read or quarantine evidence ledger", moveError);
      }
      return List.of();
    }
  }

  /** Atomically replaces a user's ledger with {@code items}, which must be immutable. */
  void write(String userId, List<EvidenceItem> items) throws IOException {
    Files.createDirectories(directory);
    Path target = fileFor(userId);
    byte[] content =
        mapper
            .writerWithDefaultPrettyPrinter()
            .writeValueAsString(new LedgerFile(SCHEMA_VERSION, userId, items))
            .getBytes(StandardCharsets.UTF_8);
    Path temp = Files.createTempFile(directory, target.getFileName().toString(), ".tmp");
    try {
      try (FileChannel channel =
          FileChannel.open(temp, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING)) {
        ByteBuffer buffer = ByteBuffer.wrap(content);
        while (buffer.hasRemaining()) {
          channel.write(buffer);
        }
        channel.force(true);
      }
      try {
        Files.move(
            temp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
      } catch (AtomicMoveNotSupportedException e) {
        Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING);
      }
    } finally {
      Files.deleteIfExists(temp);
    }
  }

  /**
   * A file-name-safe key for a user id: a readable, sanitized prefix plus a hash of the exact id,
   * so ids that sanitize to the same prefix never share a file.
   */
  static String safeUserKey(String userId) {
    if (userId == null || userId.isBlank()) {
      throw new IllegalArgumentException("userId is required");
    }
    String readable = userId.trim().toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9._-]", "_");
    readable = readable.replaceAll("^[._-]+", "");
    if (readable.length() > MAX_READABLE_KEY_LENGTH) {
      readable = readable.substring(0, MAX_READABLE_KEY_LENGTH);
    }
    try {
      byte[] digest =
          MessageDigest.getInstance("SHA-256").digest(userId.getBytes(StandardCharsets.UTF_8));
      String hash = HexFormat.of().formatHex(digest, 0, 6);
      return readable.isEmpty() ? hash : readable + "-" + hash;
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("SHA-256 is not available", e);
    }
  }

  /** On-disk shape of a ledger file. */
  record LedgerFile(int schemaVersion, String userId, List<EvidenceItem> items) {}
}
