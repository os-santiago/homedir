package com.scanales.homedir.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

@ApplicationScoped
public class BackupArchiveService {

  private static final Logger LOG = Logger.getLogger(BackupArchiveService.class);

  static final String MANIFEST_ENTRY = "backup-manifest.json";
  static final String STAGING_PREFIX = ".restore-staging-";
  private static final int COPY_BUFFER_BYTES = 8192;

  @Inject ObjectMapper objectMapper;

  // Field initializers mirror the config defaults so the service also works when constructed
  // directly (unit tests).
  @ConfigProperty(name = "homedir.backup.restore.max-entries", defaultValue = "20000")
  int maxEntries = 20_000;

  @ConfigProperty(name = "homedir.backup.restore.max-entry-bytes", defaultValue = "268435456")
  long maxEntryBytes = 256L * 1024 * 1024;

  @ConfigProperty(name = "homedir.backup.restore.max-total-bytes", defaultValue = "2147483648")
  long maxTotalBytes = 2L * 1024 * 1024 * 1024;

  @ConfigProperty(name = "homedir.backup.restore.max-manifest-bytes", defaultValue = "65536")
  int maxManifestBytes = 64 * 1024;

  /** Result of {@link #inspectArchive(InputStream)}. */
  public record ArchiveStats(int entries, long totalUncompressedBytes) {}

  /** Raised when an archive exceeds one of the configured decompression limits. */
  public static class ArchiveLimitException extends IOException {
    private final String reason;
    private final long limit;

    public ArchiveLimitException(String reason, long limit) {
      super(reason + " (limit=" + limit + ")");
      this.reason = reason;
      this.limit = limit;
    }

    public String reason() {
      return reason;
    }

    public long limit() {
      return limit;
    }
  }

  /** Counts entries and bytes actually decompressed; ZIP header sizes are never trusted. */
  private final class LimitTracker {
    private int entries;
    private long totalBytes;

    void onEntry() throws ArchiveLimitException {
      if (++entries > maxEntries) {
        throw new ArchiveLimitException("max_entries_exceeded", maxEntries);
      }
    }

    void copy(InputStream in, OutputStream out, long entryLimit, boolean manifest)
        throws IOException {
      byte[] buffer = new byte[COPY_BUFFER_BYTES];
      long entryBytes = 0;
      int read;
      while ((read = in.read(buffer)) != -1) {
        entryBytes += read;
        totalBytes += read;
        if (entryBytes > entryLimit) {
          throw new ArchiveLimitException(
              manifest ? "max_manifest_bytes_exceeded" : "max_entry_bytes_exceeded", entryLimit);
        }
        if (totalBytes > maxTotalBytes) {
          throw new ArchiveLimitException("max_total_bytes_exceeded", maxTotalBytes);
        }
        out.write(buffer, 0, read);
      }
    }
  }

  public byte[] createArchive(Path dataDir, String appVersion) throws IOException {
    ByteArrayOutputStream baos = new ByteArrayOutputStream();
    try (ZipOutputStream zos = new ZipOutputStream(baos, StandardCharsets.UTF_8)) {
      List<Path> files = new ArrayList<>();
      if (Files.exists(dataDir)) {
        try (var stream = Files.walk(dataDir)) {
          stream
              .filter(Files::isRegularFile)
              .sorted(Comparator.comparing(Path::toString))
              .forEach(files::add);
        }
      }

      for (Path file : files) {
        String entryName = toEntryName(dataDir.relativize(file));
        ZipEntry entry = new ZipEntry(entryName);
        zos.putNextEntry(entry);
        try (InputStream in = Files.newInputStream(file)) {
          in.transferTo(zos);
        }
        zos.closeEntry();
      }

      String manifest =
          "{\n"
              + "  \"generated_at\": \""
              + Instant.now()
              + "\",\n"
              + "  \"app_version\": \""
              + escapeJson(appVersion)
              + "\",\n"
              + "  \"files\": "
              + files.size()
              + "\n"
              + "}\n";
      ZipEntry manifestEntry = new ZipEntry(MANIFEST_ENTRY);
      zos.putNextEntry(manifestEntry);
      zos.write(manifest.getBytes(StandardCharsets.UTF_8));
      zos.closeEntry();
    }
    return baos.toByteArray();
  }

  /**
   * Pre-flight check: validates an archive against the configured decompression limits without
   * writing anything to disk. Entries are fully decompressed into a discarding sink, so the
   * reported total is the number of bytes the archive actually expands to, not the sizes declared
   * in the ZIP headers.
   *
   * @return the entry count and the total uncompressed bytes
   * @throws ArchiveLimitException if any limit is exceeded
   */
  public ArchiveStats inspectArchive(InputStream zipInput) throws IOException {
    LimitTracker tracker = new LimitTracker();
    try (ZipInputStream zis = new ZipInputStream(zipInput, StandardCharsets.UTF_8)) {
      ZipEntry entry;
      while ((entry = zis.getNextEntry()) != null) {
        tracker.onEntry();
        boolean manifest = isManifest(entry);
        tracker.copy(zis, OutputStream.nullOutputStream(), entryLimit(manifest), manifest);
        zis.closeEntry();
      }
    }
    return new ArchiveStats(tracker.entries, tracker.totalBytes);
  }

  /**
   * Restores the archive into {@code dataDir}. Entries are first extracted into a staging directory
   * inside {@code dataDir} while the decompression limits are enforced on the bytes actually
   * written. Only after the whole archive has been extracted are the staged files moved over the
   * live data; on any failure (limit violation, path traversal, I/O error) the staging directory is
   * deleted and the live data is left untouched.
   *
   * @throws ArchiveLimitException if any decompression limit is exceeded
   */
  public int restoreArchive(InputStream zipInput, Path dataDir) throws IOException {
    Files.createDirectories(dataDir);
    Path root = dataDir.toRealPath();
    Path staging = Files.createTempDirectory(root, STAGING_PREFIX);
    try {
      LimitTracker tracker = new LimitTracker();
      int restoredFiles = 0;
      try (ZipInputStream zis = new ZipInputStream(zipInput, StandardCharsets.UTF_8)) {
        ZipEntry entry;
        while ((entry = zis.getNextEntry()) != null) {
          tracker.onEntry();
          String rawName = entry.getName() == null ? "" : entry.getName().trim();
          if (rawName.isBlank()) {
            zis.closeEntry();
            continue;
          }
          if (rawName.contains("\0")) {
            throw new IOException("null_byte_in_entry_name");
          }
          if (isManifest(entry)) {
            tracker.copy(zis, OutputStream.nullOutputStream(), entryLimit(true), true);
            zis.closeEntry();
            continue;
          }

          Path target = safeResolve(root, rawName);
          // Verify target is inside root BEFORE writing anything.
          verifyInsideRoot(target, root);
          Path relative = root.relativize(target);
          if (relative.getNameCount() == 0
              || relative.getName(0).toString().startsWith(STAGING_PREFIX)) {
            throw new IOException("reserved_entry_name:" + rawName);
          }
          // Reject symlinks: a symlink in the data dir could point outside root.
          if (Files.isSymbolicLink(target)) {
            throw new IOException("symbolic_link_not_allowed:" + rawName);
          }

          Path stagedTarget = staging.resolve(relative.toString()).normalize();
          verifyInsideRoot(stagedTarget, staging);
          if (entry.isDirectory()) {
            Files.createDirectories(stagedTarget);
            zis.closeEntry();
            continue;
          }
          Path stagedParent = stagedTarget.getParent();
          if (stagedParent != null) {
            Files.createDirectories(stagedParent);
          }
          try (OutputStream out =
              Files.newOutputStream(
                  stagedTarget,
                  StandardOpenOption.CREATE,
                  StandardOpenOption.TRUNCATE_EXISTING,
                  StandardOpenOption.WRITE)) {
            tracker.copy(zis, out, entryLimit(false), false);
          }
          restoredFiles++;
          zis.closeEntry();
        }
      }
      commitStaging(staging, root);
      return restoredFiles;
    } finally {
      deleteRecursively(staging);
    }
  }

  private long entryLimit(boolean manifest) {
    return manifest ? Math.min(maxManifestBytes, maxEntryBytes) : maxEntryBytes;
  }

  private static boolean isManifest(ZipEntry entry) {
    String name = entry.getName() == null ? "" : entry.getName().trim();
    return MANIFEST_ENTRY.equals(name);
  }

  private static void commitStaging(Path staging, Path root) throws IOException {
    List<Path> staged = new ArrayList<>();
    try (var stream = Files.walk(staging)) {
      stream.filter(p -> !p.equals(staging)).sorted().forEach(staged::add);
    }
    for (Path source : staged) {
      Path dest = root.resolve(staging.relativize(source).toString()).normalize();
      if (Files.isDirectory(source, LinkOption.NOFOLLOW_LINKS)) {
        Files.createDirectories(dest);
        verifyInsideRoot(dest, root);
        continue;
      }
      Path parent = dest.getParent();
      if (parent != null) {
        Files.createDirectories(parent);
        verifyInsideRoot(parent, root);
      }
      if (Files.isSymbolicLink(dest)) {
        throw new IOException("symbolic_link_not_allowed:" + root.relativize(dest));
      }
      verifyInsideRoot(dest, root);
      try {
        Files.move(
            source, dest, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
      } catch (AtomicMoveNotSupportedException e) {
        Files.move(source, dest, StandardCopyOption.REPLACE_EXISTING);
      }
    }
  }

  private static void deleteRecursively(Path dir) {
    if (!Files.exists(dir, LinkOption.NOFOLLOW_LINKS)) {
      return;
    }
    try (var stream = Files.walk(dir)) {
      stream
          .sorted(Comparator.reverseOrder())
          .forEach(
              p -> {
                try {
                  Files.deleteIfExists(p);
                } catch (IOException e) {
                  LOG.warnf("Could not delete restore staging path %s: %s", p, e.getMessage());
                }
              });
    } catch (IOException e) {
      LOG.warnf("Could not clean up restore staging dir %s: %s", dir, e.getMessage());
    }
  }

  static Path safeResolve(Path root, String entryName) throws IOException {
    String normalized = entryName.replace('\\', '/');
    boolean hadLeadingSlash = normalized.startsWith("/");
    while (normalized.startsWith("/")) {
      normalized = normalized.substring(1);
    }
    if (hadLeadingSlash) {
      throw new IOException("zip_absolute_path_detected");
    }
    if (normalized.isBlank()) {
      throw new IOException("invalid_entry_name");
    }
    if (normalized.contains("../") || normalized.contains("..\\") || normalized.startsWith("..")) {
      throw new IOException("zip_path_traversal_detected");
    }
    if (normalized.matches("^[A-Za-z]:.*")) {
      throw new IOException("zip_absolute_path_detected");
    }
    return root.resolve(normalized).normalize();
  }

  private static void verifyInsideRoot(Path target, Path root) throws IOException {
    // Use toRealPath() when the file exists (post-write check), otherwise
    // fall back to toAbsolutePath().normalize() (pre-write check).
    Path resolved;
    if (Files.exists(target)) {
      resolved = target.toRealPath();
    } else {
      resolved = target.toAbsolutePath().normalize();
    }
    if (!resolved.startsWith(root)) {
      throw new IOException("zip_outside_data_dir");
    }
  }

  private static String toEntryName(Path relativePath) {
    String name = relativePath.toString().replace('\\', '/');
    while (name.startsWith("/")) {
      name = name.substring(1);
    }
    return name;
  }

  private static String escapeJson(String raw) {
    if (raw == null) {
      return "";
    }
    return raw.replace("\\", "\\\\").replace("\"", "\\\"");
  }

  private static byte[] readBounded(InputStream in, int maxBytes) throws IOException {
    byte[] data = in.readNBytes(maxBytes);
    if (data.length == maxBytes && in.read() != -1) {
      throw new ArchiveLimitException("max_manifest_bytes_exceeded", maxBytes);
    }
    return data;
  }

  /**
   * Reads the {@code app_version} field from the {@code backup-manifest.json} entry inside the
   * given ZIP stream. The manifest read is bounded by {@code
   * homedir.backup.restore.max-manifest-bytes} and the number of entries scanned by {@code
   * homedir.backup.restore.max-entries}.
   *
   * @return the version string from the manifest, or empty if not found
   * @throws ArchiveLimitException if the manifest or entry count exceeds the configured limit
   */
  public Optional<String> readManifestVersion(InputStream zipInput) throws IOException {
    try (ZipInputStream zis = new ZipInputStream(zipInput, StandardCharsets.UTF_8)) {
      ZipEntry entry;
      int entries = 0;
      while ((entry = zis.getNextEntry()) != null) {
        if (++entries > maxEntries) {
          throw new ArchiveLimitException("max_entries_exceeded", maxEntries);
        }
        if (isManifest(entry)) {
          String content = new String(readBounded(zis, maxManifestBytes), StandardCharsets.UTF_8);
          zis.closeEntry();
          JsonNode node = objectMapper.readTree(content);
          JsonNode versionNode = node.get("app_version");
          if (versionNode != null && !versionNode.isNull()) {
            return Optional.ofNullable(versionNode.asText(null));
          }
          return Optional.empty();
        }
        zis.closeEntry();
      }
    }
    return Optional.empty();
  }
}
