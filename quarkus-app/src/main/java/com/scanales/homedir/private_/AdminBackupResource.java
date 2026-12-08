package com.scanales.homedir.private_;

import com.scanales.homedir.cfp.CfpSubmissionService;
import com.scanales.homedir.service.BackupArchiveService;
import com.scanales.homedir.service.EventService;
import com.scanales.homedir.service.PersistenceService;
import com.scanales.homedir.service.SpeakerService;
import com.scanales.homedir.util.AdminUtils;
import io.quarkus.qute.CheckedTemplate;
import io.quarkus.qute.TemplateInstance;
import io.quarkus.security.Authenticated;
import io.quarkus.security.identity.SecurityIdentity;
import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.FormParam;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.UriBuilder;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;
import org.jboss.resteasy.reactive.multipart.FileUpload;

@Path("/private/admin/backup")
public class AdminBackupResource {

  @CheckedTemplate
  static class Templates {
    static native TemplateInstance index(String message);
  }

  @Inject SecurityIdentity identity;

  @Inject EventService eventService;

  @Inject SpeakerService speakerService;

  @Inject PersistenceService persistence;

  @Inject CfpSubmissionService cfpSubmissionService;

  @Inject BackupArchiveService backupArchiveService;

  @ConfigProperty(name = "quarkus.application.version")
  String appVersion;

  @ConfigProperty(name = "homedir.data.dir", defaultValue = "data")
  String dataDirPath;

  private static final Logger LOG = Logger.getLogger(AdminBackupResource.class);

  /** Maximum allowed size for backup uploads (500 MB). */
  private static final long MAX_BACKUP_FILE_SIZE_BYTES = 500L * 1024 * 1024;

  private static final Pattern BACKUP_VERSION =
      Pattern.compile("backup_.*_v(\\d+\\.\\d+(?:\\.\\d+)?).*\\.zip");

  private boolean canViewAdminBackoffice() {
    return AdminUtils.canViewAdminBackoffice(identity);
  }

  private boolean canManageAdminBackoffice() {
    return AdminUtils.canManageAdminBackoffice(identity);
  }

  @GET
  @Authenticated
  @Produces(MediaType.TEXT_HTML)
  public Response index(@QueryParam("msg") String message) {
    if (!canViewAdminBackoffice()) {
      return Response.status(Response.Status.FORBIDDEN).build();
    }
    return Response.ok(Templates.index(message)).build();
  }

  @GET
  @Path("/download")
  @Authenticated
  @Produces("application/zip")
  public Response download() {
    if (!canManageAdminBackoffice()) {
      return Response.status(Response.Status.FORBIDDEN).build();
    }
    try {
      persistence.flush();
      java.nio.file.Path dataDir = resolveDataDir();
      if (!Files.exists(dataDir)) {
        return Response.status(Response.Status.BAD_REQUEST)
            .entity("\u274c Error: No hay datos para respaldar.")
            .type(MediaType.TEXT_PLAIN + ";charset=UTF-8")
            .build();
      }

      byte[] data = backupArchiveService.createArchive(dataDir, appVersion);
      String ts = DateTimeFormatter.ofPattern("yyyy-MM-dd_HH-mm-ss").format(LocalDateTime.now());
      String filename = String.format("backup_%s_v%s.zip", ts, appVersion);
      LOG.infov("Generated backup {0}", filename);
      return Response.ok(data)
          .header("Content-Disposition", "attachment; filename=" + filename)
          .build();
    } catch (Exception e) {
      LOG.error("Failed to generate backup", e);
      return Response.serverError()
          .entity("\u274c Error al generar el backup.")
          .type(MediaType.TEXT_PLAIN + ";charset=UTF-8")
          .build();
    }
  }

  @POST
  @Path("/upload")
  @Authenticated
  @Consumes(MediaType.MULTIPART_FORM_DATA)
  public Response upload(@FormParam("file") FileUpload file) {
    String redirect = "/private/admin/backup";
    if (!canManageAdminBackoffice()) {
      return Response.status(Response.Status.FORBIDDEN).build();
    }
    if (file == null || file.size() == 0) {
      LOG.warn("No file uploaded for restore");
      return Response.seeOther(
              UriBuilder.fromPath(redirect).queryParam("msg", "\u274c Archivo inválido.").build())
          .build();
    }
    if (file.size() > MAX_BACKUP_FILE_SIZE_BYTES) {
      LOG.warnf(
          "Backup file too large: %d bytes (max=%d)", file.size(), MAX_BACKUP_FILE_SIZE_BYTES);
      return Response.seeOther(
              UriBuilder.fromPath(redirect)
                  .queryParam("msg", "\u274c Archivo demasiado grande (m\u00e1x 500MB).")
                  .build())
          .build();
    }
    String fileName = file.fileName();
    if (fileName == null || !fileName.endsWith(".zip")) {
      LOG.warnf("Invalid backup type: %s", fileName);
      return Response.seeOther(
              UriBuilder.fromPath(redirect).queryParam("msg", "\u274c Archivo no es ZIP.").build())
          .build();
    }
    java.nio.file.Path dataDir = resolveDataDir();
    try {
      Files.createDirectories(dataDir);
      long free = dataDir.toFile().getUsableSpace();
      long size = file.size();
      if (free < size) {
        LOG.warn("Not enough disk space for restore");
        return Response.seeOther(
                UriBuilder.fromPath(redirect)
                    .queryParam("msg", "\u274c Espacio insuficiente.")
                    .build())
            .build();
      }

      // Pre-flight: decompress into a discarding sink to enforce entry-count and size limits
      // (zip bomb protection) and learn the real expanded size before touching the data dir.
      BackupArchiveService.ArchiveStats stats;
      try (InputStream inspectIn = Files.newInputStream(file.filePath())) {
        stats = backupArchiveService.inspectArchive(inspectIn);
      }
      if (free < stats.totalUncompressedBytes()) {
        LOG.warnf(
            "Not enough disk space for restore: expanded=%d bytes, free=%d bytes",
            stats.totalUncompressedBytes(), free);
        return Response.seeOther(
                UriBuilder.fromPath(redirect)
                    .queryParam("msg", "\u274c Espacio insuficiente.")
                    .build())
            .build();
      }

      // Validate version compatibility from the backup-manifest.json inside the ZIP.
      // Falls back to the filename pattern for older backups without a manifest.
      String backupVersion;
      try (InputStream manifestIn = Files.newInputStream(file.filePath())) {
        Optional<String> manifestVersion = backupArchiveService.readManifestVersion(manifestIn);
        if (manifestVersion.isPresent()) {
          backupVersion = manifestVersion.get();
        } else {
          Matcher matcher = BACKUP_VERSION.matcher(fileName);
          if (!matcher.matches()) {
            LOG.warnf("Backup has no manifest and filename does not encode version: %s", fileName);
            return Response.seeOther(
                    UriBuilder.fromPath(redirect)
                        .queryParam("msg", "\u274c Versión incompatible.")
                        .build())
                .build();
          }
          backupVersion = matcher.group(1);
        }
      }
      if (!isCompatibleVersion(backupVersion)) {
        LOG.warnf("Incompatible backup version: %s (app=%s)", backupVersion, appVersion);
        return Response.seeOther(
                UriBuilder.fromPath(redirect)
                    .queryParam("msg", "\u274c Versión incompatible.")
                    .build())
            .build();
      }

      // Flush pending writes BEFORE restoring so they do not overwrite restored files.
      persistence.flush();

      int restoredFiles;
      try (InputStream in = Files.newInputStream(file.filePath())) {
        restoredFiles = backupArchiveService.restoreArchive(in, dataDir);
      }

      eventService.reload();
      speakerService.reload();
      cfpSubmissionService.reloadFromDisk();
      LOG.infof("Backup restored from %s (files=%d)", fileName, restoredFiles);
      return Response.seeOther(
              UriBuilder.fromPath(redirect).queryParam("msg", "\u2705 Backup restaurado.").build())
          .build();
    } catch (BackupArchiveService.ArchiveLimitException e) {
      LOG.warnf("Backup %s rejected: %s", fileName, e.getMessage());
      return Response.seeOther(
              UriBuilder.fromPath(redirect)
                  .queryParam(
                      "msg",
                      "\u274c Backup rechazado: excede los l\u00edmites de restauraci\u00f3n ("
                          + e.reason()
                          + ").")
                  .build())
          .build();
    } catch (Exception e) {
      LOG.error("Failed to restore backup", e);
      return Response.seeOther(
              UriBuilder.fromPath(redirect).queryParam("msg", "\u274c Error al restaurar.").build())
          .build();
    }
  }

  /** Accept same major.minor, even if patch differs. */
  private boolean isCompatibleVersion(String backupVersion) {
    String[] appParts = appVersion.split("\\.");
    String[] backupParts = backupVersion.split("\\.");
    if (appParts.length < 2 || backupParts.length < 2) {
      return false;
    }
    boolean sameMajorMinor =
        appParts[0].equals(backupParts[0]) && appParts[1].equals(backupParts[1]);
    if (!sameMajorMinor) {
      return false;
    }
    // If major.minor matches, allow different patch levels
    return true;
  }

  private java.nio.file.Path resolveDataDir() {
    String sysProp = System.getProperty("homedir.data.dir");
    String resolved = (sysProp != null && !sysProp.isBlank()) ? sysProp : dataDirPath;
    return Paths.get(resolved);
  }
}
