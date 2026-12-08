package com.scanales.homedir.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

public class BackupArchiveServiceTest {

  @TempDir Path tempDir;

  private final BackupArchiveService service = new BackupArchiveService();

  @BeforeEach
  void setUp() {
    service.objectMapper = new ObjectMapper();
  }

  @Test
  void createArchiveIncludesNestedFilesAndManifest() throws Exception {
    Path dataDir = tempDir.resolve("data");
    Files.createDirectories(dataDir.resolve("nested").resolve("deep"));
    Files.writeString(dataDir.resolve("events.json"), "{}", StandardCharsets.UTF_8);
    Files.writeString(
        dataDir.resolve("nested").resolve("deep").resolve("cfp-submissions.json"),
        "{}",
        StandardCharsets.UTF_8);

    byte[] zip = service.createArchive(dataDir, "3.338.0");
    assertTrue(zip.length > 0);

    Path restoreDir = tempDir.resolve("restore");
    int restored = service.restoreArchive(new ByteArrayInputStream(zip), restoreDir);

    assertEquals(2, restored);
    assertTrue(Files.exists(restoreDir.resolve("events.json")));
    assertTrue(
        Files.exists(restoreDir.resolve("nested").resolve("deep").resolve("cfp-submissions.json")));
  }

  @Test
  void safeResolveRejectsPathTraversal() {
    assertThrows(
        Exception.class, () -> BackupArchiveService.safeResolve(tempDir, "../secrets.txt"));
    assertThrows(
        Exception.class, () -> BackupArchiveService.safeResolve(tempDir, "..\\secrets.txt"));
    assertThrows(Exception.class, () -> BackupArchiveService.safeResolve(tempDir, "/etc/passwd"));
  }

  @Test
  void restoreArchiveRejectsZipSlipEntries() throws Exception {
    ByteArrayOutputStream baos = new ByteArrayOutputStream();
    try (ZipOutputStream zos = new ZipOutputStream(baos, StandardCharsets.UTF_8)) {
      zos.putNextEntry(new ZipEntry("../escape.txt"));
      zos.write("bad".getBytes(StandardCharsets.UTF_8));
      zos.closeEntry();
    }

    byte[] zip = baos.toByteArray();
    Path restoreDir = tempDir.resolve("restore");
    Files.createDirectories(restoreDir);

    Exception error =
        assertThrows(
            Exception.class,
            () -> service.restoreArchive(new ByteArrayInputStream(zip), restoreDir));
    assertNotNull(error.getMessage());
  }

  @Test
  void readManifestVersionExtractsVersionFromArchive() throws Exception {
    Path dataDir = tempDir.resolve("data");
    Files.createDirectories(dataDir);
    Files.writeString(dataDir.resolve("events.json"), "{}", StandardCharsets.UTF_8);

    byte[] zip = service.createArchive(dataDir, "3.403.1");
    Optional<String> version = service.readManifestVersion(new ByteArrayInputStream(zip));

    assertTrue(version.isPresent());
    assertEquals("3.403.1", version.get());
  }

  @Test
  void readManifestVersionReturnsEmptyWhenNoManifest() throws Exception {
    ByteArrayOutputStream baos = new ByteArrayOutputStream();
    try (ZipOutputStream zos = new ZipOutputStream(baos, StandardCharsets.UTF_8)) {
      zos.putNextEntry(new ZipEntry("events.json"));
      zos.write("{}".getBytes(StandardCharsets.UTF_8));
      zos.closeEntry();
    }

    Optional<String> version =
        service.readManifestVersion(new ByteArrayInputStream(baos.toByteArray()));
    assertTrue(version.isEmpty());
  }

  @Test
  void restoreWorksRegardlessOfFilenameWhenManifestPresent() throws Exception {
    Path dataDir = tempDir.resolve("data");
    Files.createDirectories(dataDir);
    Files.writeString(
        dataDir.resolve("events.json"), "{\"key\":\"value\"}", StandardCharsets.UTF_8);

    byte[] zip = service.createArchive(dataDir, "3.403.1");

    // The restore should work even though we are not relying on a filename pattern.
    Path restoreDir = tempDir.resolve("restore");
    int restored = service.restoreArchive(new ByteArrayInputStream(zip), restoreDir);
    assertEquals(1, restored);
    assertTrue(Files.exists(restoreDir.resolve("events.json")));

    // The manifest version should be readable regardless of the original filename.
    Optional<String> version = service.readManifestVersion(new ByteArrayInputStream(zip));
    assertTrue(version.isPresent());
    assertEquals("3.403.1", version.get());
  }

  @Test
  void restoreArchiveRejectsNullByteInEntryName() throws Exception {
    ByteArrayOutputStream baos = new ByteArrayOutputStream();
    try (ZipOutputStream zos = new ZipOutputStream(baos, StandardCharsets.UTF_8)) {
      zos.putNextEntry(new ZipEntry("evil\0.txt"));
      zos.write("bad".getBytes(StandardCharsets.UTF_8));
      zos.closeEntry();
    }

    byte[] zip = baos.toByteArray();
    Path restoreDir = tempDir.resolve("restore-nullbyte");
    Files.createDirectories(restoreDir);

    assertThrows(
        Exception.class, () -> service.restoreArchive(new ByteArrayInputStream(zip), restoreDir));
  }

  @Test
  void restoreArchiveRejectsSymlinkAtTarget() throws Exception {
    Path restoreDir = tempDir.resolve("restore-symlink");
    Files.createDirectories(restoreDir);
    // Create a symlink inside the restore dir pointing outside
    Path outsideFile = tempDir.resolve("outside-secret.txt");
    Files.writeString(outsideFile, "secret", StandardCharsets.UTF_8);
    Path link = restoreDir.resolve("stolen-link.txt");
    try {
      Files.createSymbolicLink(link, outsideFile);
    } catch (UnsupportedOperationException | java.nio.file.FileSystemException e) {
      // Symlinks not supported on this filesystem - skip test
      return;
    }

    // Create a ZIP that tries to write to the symlink path
    ByteArrayOutputStream baos = new ByteArrayOutputStream();
    try (ZipOutputStream zos = new ZipOutputStream(baos, StandardCharsets.UTF_8)) {
      zos.putNextEntry(new ZipEntry("stolen-link.txt"));
      zos.write("overwritten".getBytes(StandardCharsets.UTF_8));
      zos.closeEntry();
    }

    assertThrows(
        Exception.class,
        () -> service.restoreArchive(new ByteArrayInputStream(baos.toByteArray()), restoreDir));
  }

  // --- Decompression limits (issue #1529) ---

  private static byte[] zipOf(Map<String, Integer> entrySizes) throws Exception {
    ByteArrayOutputStream baos = new ByteArrayOutputStream();
    try (ZipOutputStream zos = new ZipOutputStream(baos, StandardCharsets.UTF_8)) {
      for (Map.Entry<String, Integer> e : entrySizes.entrySet()) {
        zos.putNextEntry(new ZipEntry(e.getKey()));
        // Highly compressible content: small archive, large expansion.
        zos.write(new byte[e.getValue()]);
        zos.closeEntry();
      }
    }
    return baos.toByteArray();
  }

  private static void assertNoStagingLeft(Path dir) throws Exception {
    try (var stream = Files.list(dir)) {
      assertTrue(
          stream.noneMatch(
              p -> p.getFileName().toString().startsWith(BackupArchiveService.STAGING_PREFIX)),
          "staging directory must be removed");
    }
  }

  private BackupArchiveService.ArchiveLimitException assertRestoreRejected(
      byte[] zip, Path restoreDir, String reason) {
    BackupArchiveService.ArchiveLimitException error =
        assertThrows(
            BackupArchiveService.ArchiveLimitException.class,
            () -> service.restoreArchive(new ByteArrayInputStream(zip), restoreDir));
    assertEquals(reason, error.reason());
    BackupArchiveService.ArchiveLimitException inspectError =
        assertThrows(
            BackupArchiveService.ArchiveLimitException.class,
            () -> service.inspectArchive(new ByteArrayInputStream(zip)));
    assertEquals(reason, inspectError.reason());
    return error;
  }

  @Test
  void restoreRejectsTooManyEntries() throws Exception {
    service.maxEntries = 5;
    Map<String, Integer> entries = new LinkedHashMap<>();
    for (int i = 0; i < 6; i++) {
      entries.put("file-" + i + ".json", 2);
    }
    Path restoreDir = tempDir.resolve("restore-entries");

    assertRestoreRejected(zipOf(entries), restoreDir, "max_entries_exceeded");
    assertNoStagingLeft(restoreDir);
    assertFalse(Files.exists(restoreDir.resolve("file-0.json")));
  }

  @Test
  void restoreRejectsOversizedEntryWithoutTrustingHeaderSize() throws Exception {
    service.maxEntryBytes = 1024;
    // ZipOutputStream with DEFLATED writes sizes in a trailing data descriptor, so the
    // local header ZipInputStream reads declares an unknown size (-1): only counting works.
    byte[] zip = zipOf(Map.of("big.json", 4096));
    Path restoreDir = tempDir.resolve("restore-entry");

    assertRestoreRejected(zip, restoreDir, "max_entry_bytes_exceeded");
    assertNoStagingLeft(restoreDir);
    assertFalse(Files.exists(restoreDir.resolve("big.json")));
  }

  @Test
  void restoreRejectsOversizedTotalAcrossEntriesUnderPerEntryLimit() throws Exception {
    service.maxEntryBytes = 1000;
    service.maxTotalBytes = 2500;
    Map<String, Integer> entries = new LinkedHashMap<>();
    entries.put("a.json", 900);
    entries.put("b.json", 900);
    entries.put("c.json", 900);
    Path restoreDir = tempDir.resolve("restore-total");

    assertRestoreRejected(zipOf(entries), restoreDir, "max_total_bytes_exceeded");
    assertNoStagingLeft(restoreDir);
  }

  @Test
  void oversizedManifestIsRejectedSafely() throws Exception {
    service.maxManifestBytes = 128;
    Map<String, Integer> entries = new LinkedHashMap<>();
    entries.put("events.json", 2);
    entries.put(BackupArchiveService.MANIFEST_ENTRY, 10_000);
    byte[] zip = zipOf(entries);

    BackupArchiveService.ArchiveLimitException error =
        assertThrows(
            BackupArchiveService.ArchiveLimitException.class,
            () -> service.readManifestVersion(new ByteArrayInputStream(zip)));
    assertEquals("max_manifest_bytes_exceeded", error.reason());

    Path restoreDir = tempDir.resolve("restore-manifest");
    assertRestoreRejected(zip, restoreDir, "max_manifest_bytes_exceeded");
    assertNoStagingLeft(restoreDir);
  }

  @Test
  void manifestExactlyAtLimitIsAccepted() throws Exception {
    byte[] manifest = "{\"app_version\":\"3.403.1\"}".getBytes(StandardCharsets.UTF_8);
    service.maxManifestBytes = manifest.length;
    ByteArrayOutputStream baos = new ByteArrayOutputStream();
    try (ZipOutputStream zos = new ZipOutputStream(baos, StandardCharsets.UTF_8)) {
      zos.putNextEntry(new ZipEntry(BackupArchiveService.MANIFEST_ENTRY));
      zos.write(manifest);
      zos.closeEntry();
    }

    Optional<String> version =
        service.readManifestVersion(new ByteArrayInputStream(baos.toByteArray()));
    assertEquals(Optional.of("3.403.1"), version);
  }

  @Test
  void validArchiveWithinLimitsRestoresAndReportsStats() throws Exception {
    service.maxEntries = 10;
    service.maxEntryBytes = 1024;
    service.maxTotalBytes = 4096;
    Path dataDir = tempDir.resolve("data-valid");
    Files.createDirectories(dataDir.resolve("nested"));
    Files.writeString(dataDir.resolve("events.json"), "{\"a\":1}", StandardCharsets.UTF_8);
    Files.writeString(
        dataDir.resolve("nested").resolve("speakers.json"), "[]", StandardCharsets.UTF_8);
    byte[] zip = service.createArchive(dataDir, "3.403.1");

    BackupArchiveService.ArchiveStats stats = service.inspectArchive(new ByteArrayInputStream(zip));
    assertEquals(3, stats.entries());
    assertTrue(stats.totalUncompressedBytes() > 0);

    Path restoreDir = tempDir.resolve("restore-valid");
    int restored = service.restoreArchive(new ByteArrayInputStream(zip), restoreDir);
    assertEquals(2, restored);
    assertEquals(
        "{\"a\":1}", Files.readString(restoreDir.resolve("events.json"), StandardCharsets.UTF_8));
    assertEquals(
        "[]",
        Files.readString(
            restoreDir.resolve("nested").resolve("speakers.json"), StandardCharsets.UTF_8));
    assertNoStagingLeft(restoreDir);
  }

  @Test
  void abortedRestoreCleansPartialOutputAndKeepsLiveData() throws Exception {
    service.maxEntryBytes = 1024;
    Path restoreDir = tempDir.resolve("restore-partial");
    Files.createDirectories(restoreDir);
    Files.writeString(restoreDir.resolve("events.json"), "original", StandardCharsets.UTF_8);

    // First entries are valid and get extracted before the oversized one triggers the abort.
    Map<String, Integer> entries = new LinkedHashMap<>();
    entries.put("events.json", 100);
    entries.put("nested/new.json", 100);
    entries.put("bomb.json", 10_000);

    assertRestoreRejected(zipOf(entries), restoreDir, "max_entry_bytes_exceeded");

    assertEquals(
        "original", Files.readString(restoreDir.resolve("events.json"), StandardCharsets.UTF_8));
    assertFalse(Files.exists(restoreDir.resolve("nested")));
    assertFalse(Files.exists(restoreDir.resolve("bomb.json")));
    assertNoStagingLeft(restoreDir);
  }

  @Test
  void zipSlipAbortCleansStagingDirectory() throws Exception {
    Map<String, Integer> entries = new LinkedHashMap<>();
    entries.put("ok.json", 10);
    entries.put("../escape.txt", 10);
    Path restoreDir = tempDir.resolve("restore-slip");

    assertThrows(
        Exception.class,
        () -> service.restoreArchive(new ByteArrayInputStream(zipOf(entries)), restoreDir));
    assertFalse(Files.exists(restoreDir.resolve("ok.json")));
    assertFalse(Files.exists(tempDir.resolve("escape.txt")));
    assertNoStagingLeft(restoreDir);
  }
}
