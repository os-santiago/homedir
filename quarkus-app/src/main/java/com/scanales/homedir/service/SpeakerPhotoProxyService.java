package com.scanales.homedir.service;

import io.quarkus.logging.Log;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.io.IOException;
import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Set;
import java.util.function.Predicate;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import net.coobird.thumbnailator.Thumbnails;
import org.eclipse.microprofile.config.inject.ConfigProperty;

@ApplicationScoped
public class SpeakerPhotoProxyService {

  private static final Set<String> ALLOWED_PHOTO_DOMAINS =
      Set.of(
          "avatars.githubusercontent.com",
          "githubusercontent.com",
          "gravatar.com",
          "www.gravatar.com",
          "secure.gravatar.com",
          "lh3.googleusercontent.com", // Google Photos public URLs
          "drive.google.com", // migrated via direct download endpoint
          "drive.usercontent.google.com", // redirect target of drive.google.com/uc downloads
          "cloudinary.com",
          "res.cloudinary.com",
          "imgur.com",
          "i.imgur.com");

  /** Maximum redirects followed per fetch; every hop is re-validated (issue #1528). */
  static final int MAX_REDIRECTS = 3;

  private static final String USER_AGENT =
      "HomedirBot/1.0 (+https://homedir.opensourcesantiago.io)";

  private static final Pattern DRIVE_VIEW_PATTERN =
      Pattern.compile("drive\\.google\\.com/file/d/([A-Za-z0-9_-]+)");

  @ConfigProperty(name = "speaker.photo.cache.enabled", defaultValue = "true")
  boolean cacheEnabled;

  @ConfigProperty(name = "speaker.photo.cache.ttl-days", defaultValue = "7")
  int cacheTtlDays;

  @ConfigProperty(name = "speaker.photo.fetch.timeout-seconds", defaultValue = "10")
  int fetchTimeoutSeconds;

  @ConfigProperty(name = "speaker.photo.fetch.max-size-mb", defaultValue = "10")
  int maxSizeMb;

  @ConfigProperty(name = "speaker.photo.optimize.enabled", defaultValue = "true")
  boolean optimizeEnabled;

  @ConfigProperty(name = "speaker.photo.optimize.max-dimension", defaultValue = "400")
  int maxDimension;

  @ConfigProperty(name = "speaker.photo.optimize.quality", defaultValue = "0.85")
  double quality;

  @ConfigProperty(name = "homedir.data-dir", defaultValue = "data")
  String dataDirPath;

  @Inject SpeakerService speakerService;

  @Inject EventService eventService;

  public record PhotoResult(Path file, String contentType, String etag) {}

  public PhotoResult getPhoto(String speakerId) {
    com.scanales.homedir.model.Speaker sp = resolveSpeaker(speakerId);

    // 1. Check cache
    if (cacheEnabled && sp != null && sp.getPhotoUrl() != null) {
      PhotoResult cached = getCached(speakerId, sp.getPhotoUrl());
      if (cached != null) {
        Log.debugf("Photo cache hit for speaker %s", speakerId);
        return cached;
      }
    }

    // 2. Check local upload
    PhotoResult uploaded = getUploaded(speakerId);
    if (uploaded != null) {
      Log.debugf("Photo from local upload for speaker %s", speakerId);
      return uploaded;
    }

    // 3. Fetch and cache external URL
    if (sp != null && sp.getPhotoUrl() != null && !sp.getPhotoUrl().isBlank()) {
      PhotoResult fetched = fetchAndCache(speakerId, sp.getPhotoUrl());
      if (fetched != null) {
        Log.debugf("Photo fetched from external URL for speaker %s", speakerId);
        return fetched;
      }
    }

    // 4. Generate default avatar
    Log.debugf("Generating default avatar for speaker %s", speakerId);
    return generateDefaultAvatar(sp != null ? sp.getName() : "?");
  }

  /** Resolves a speaker from the global registry or from any event agenda. */
  private com.scanales.homedir.model.Speaker resolveSpeaker(String speakerId) {
    com.scanales.homedir.model.Speaker sp = speakerService.getSpeaker(speakerId);
    if (sp != null) {
      return sp;
    }
    for (com.scanales.homedir.model.Event event : eventService.listEvents()) {
      if (event.getAgenda() == null) {
        continue;
      }
      for (com.scanales.homedir.model.Talk talk : event.getAgenda()) {
        if (talk.getSpeakers() == null) {
          continue;
        }
        for (com.scanales.homedir.model.Speaker s : talk.getSpeakers()) {
          if (s != null && speakerId.equals(s.getId())) {
            return s;
          }
        }
      }
    }
    return null;
  }

  private PhotoResult getCached(String speakerId, String url) {
    try {
      String safeId = speakerId.replaceAll("[^a-zA-Z0-9_.-]", "_");
      String hash = hashUrl(url);
      Path cacheDir = getCacheDir();
      Path cachedFile = safeResolve(cacheDir, safeId + "_" + hash + ".jpg");
      Path metaFile = safeResolve(cacheDir, safeId + "_" + hash + ".meta");

      if (!Files.exists(cachedFile) || !Files.exists(metaFile)) {
        return null;
      }

      // Check TTL
      String metaContent = Files.readString(metaFile);
      String[] parts = metaContent.split("\n");
      if (parts.length >= 2) {
        Instant fetchedAt = Instant.parse(parts[1]);
        long daysSinceFetch = Duration.between(fetchedAt, Instant.now()).toDays();
        if (daysSinceFetch > cacheTtlDays) {
          Log.debugf("Cache expired for speaker %s (age: %d days)", speakerId, daysSinceFetch);
          Files.deleteIfExists(cachedFile);
          Files.deleteIfExists(metaFile);
          return null;
        }
      }

      String etag = generateETag(cachedFile);
      return new PhotoResult(cachedFile, "image/jpeg", etag);

    } catch (Exception e) {
      Log.warnf(e, "Error reading cache for speaker %s", speakerId);
      return null;
    }
  }

  private PhotoResult getUploaded(String speakerId) {
    try {
      String safeSpeakerId = speakerId.replaceAll("[^a-zA-Z0-9_.-]", "_");
      Path uploadsRoot = Paths.get(dataDirPath).resolve("uploads").resolve("speakers");

      String[] extensions = {".png", ".jpg", ".jpeg"};
      for (String ext : extensions) {
        Path file = safeResolve(uploadsRoot, "avatar_" + safeSpeakerId + ext);
        if (Files.exists(file)) {
          String contentType = ext.equals(".png") ? "image/png" : "image/jpeg";
          String etag = generateETag(file);
          return new PhotoResult(file, contentType, etag);
        }
      }
      return null;
    } catch (Exception e) {
      Log.warnf(e, "Error checking uploaded photo for speaker %s", speakerId);
      return null;
    }
  }

  private PhotoResult fetchAndCache(String speakerId, String url) {
    String fetchUrl = toDirectImageUrl(url);
    URI startUri;
    try {
      startUri = new URI(fetchUrl);
    } catch (Exception e) {
      Log.warnf("Rejected malformed photo URL: %s", url);
      return null;
    }
    if (!isAllowedUri(startUri, InetAddress::getAllByName)) {
      Log.warnf("Rejected photo URL from disallowed domain: %s", url);
      return null;
    }

    Path tempFile = null;
    try {
      // The client never follows redirects itself: fetchFollowingRedirects() follows them
      // manually so every hop is re-validated against the same allow-list (issue #1528).
      HttpClient client =
          HttpClient.newBuilder()
              .connectTimeout(Duration.ofSeconds(fetchTimeoutSeconds))
              .followRedirects(HttpClient.Redirect.NEVER)
              .build();

      tempFile = Files.createTempFile("speaker_photo_", ".tmp");

      HttpResponse<Path> response =
          fetchFollowingRedirects(
              client,
              startUri,
              uri -> isAllowedUri(uri, InetAddress::getAllByName),
              tempFile,
              Duration.ofSeconds(fetchTimeoutSeconds),
              MAX_REDIRECTS);

      if (response == null) {
        Log.warnf("Rejected photo fetch for speaker %s: redirect chain refused", speakerId);
        Files.deleteIfExists(tempFile);
        return null;
      }

      if (response.statusCode() != 200) {
        Log.warnf("Failed to fetch photo from %s: HTTP %d", response.uri(), response.statusCode());
        Files.deleteIfExists(tempFile);
        return null;
      }

      // Check size
      long size = Files.size(tempFile);
      if (size > maxSizeMb * 1024 * 1024) {
        Log.warnf("Photo too large from %s: %d MB", fetchUrl, size / 1024 / 1024);
        Files.deleteIfExists(tempFile);
        return null;
      }

      // Validate image
      if (!isValidImage(tempFile)) {
        Log.warnf("Invalid image from URL: %s", fetchUrl);
        Files.deleteIfExists(tempFile);
        return null;
      }

      // Optimize and cache
      if (cacheEnabled) {
        String safeId = speakerId.replaceAll("[^a-zA-Z0-9_.-]", "_");
        String hash = hashUrl(url);
        Path cacheDir = getCacheDir();
        Files.createDirectories(cacheDir);

        Path cachedFile = safeResolve(cacheDir, safeId + "_" + hash + ".jpg");
        Path metaFile = safeResolve(cacheDir, safeId + "_" + hash + ".meta");

        if (optimizeEnabled) {
          optimizeImage(tempFile, cachedFile);
        } else {
          Files.copy(tempFile, cachedFile, StandardCopyOption.REPLACE_EXISTING);
        }

        // Save metadata
        String metadata = url + "\n" + Instant.now().toString();
        Files.writeString(metaFile, metadata);

        Files.deleteIfExists(tempFile);

        String etag = generateETag(cachedFile);
        Log.infof(
            "accion=foto_speaker_cacheada speakerId=%s url=%s tamano=%d",
            speakerId, url, Files.size(cachedFile));
        return new PhotoResult(cachedFile, "image/jpeg", etag);
      } else {
        // Return temp file without caching
        String etag = generateETag(tempFile);
        return new PhotoResult(tempFile, "image/jpeg", etag);
      }

    } catch (Exception e) {
      if (e instanceof InterruptedException) {
        Thread.currentThread().interrupt();
      }
      Log.warnf(e, "Error fetching photo from %s for speaker %s", url, speakerId);
      deleteQuietly(tempFile);
      return null;
    }
  }

  /**
   * Converts a Google Drive view URL ({@code drive.google.com/file/d/{id}/view...}) into a direct
   * image URL that can be downloaded server-side. Non-Drive URLs are returned unchanged.
   */
  static String toDirectImageUrl(String url) {
    if (url == null) {
      return null;
    }
    Matcher m = DRIVE_VIEW_PATTERN.matcher(url);
    if (m.find()) {
      return "https://drive.google.com/uc?export=view&id=" + m.group(1);
    }
    return url;
  }

  /**
   * Fetches {@code start} with a client that must have redirects disabled, following up to {@code
   * maxRedirects} redirects manually. Every hop, including the first, must pass {@code validator}
   * before any request is sent to it. Only a final {@code 200} body is written to {@code target};
   * redirect and error bodies are discarded.
   *
   * @return the final non-redirect response, or {@code null} when a hop is refused, a redirect has
   *     no usable {@code Location}, or the redirect limit is exceeded
   */
  static HttpResponse<Path> fetchFollowingRedirects(
      HttpClient client,
      URI start,
      Predicate<URI> validator,
      Path target,
      Duration timeout,
      int maxRedirects)
      throws IOException, InterruptedException {
    HttpResponse.BodyHandler<Path> handler =
        info ->
            info.statusCode() == 200
                ? HttpResponse.BodySubscribers.ofFile(target)
                : HttpResponse.BodySubscribers.replacing(null);
    URI current = start;
    for (int hop = 0; hop <= maxRedirects; hop++) {
      if (!validator.test(current)) {
        Log.warnf("Rejected photo URL at hop %d: %s", hop, current);
        return null;
      }
      HttpRequest request =
          HttpRequest.newBuilder()
              .uri(current)
              .timeout(timeout)
              .header("User-Agent", USER_AGENT)
              .GET()
              .build();
      HttpResponse<Path> response = client.send(request, handler);
      if (!isRedirect(response.statusCode())) {
        return response;
      }
      String location = response.headers().firstValue("Location").orElse("").trim();
      if (location.isEmpty()) {
        Log.warnf("Rejected redirect without Location from %s", current);
        return null;
      }
      try {
        current = current.resolve(location);
      } catch (IllegalArgumentException e) {
        Log.warnf("Rejected malformed redirect Location from %s", current);
        return null;
      }
    }
    Log.warnf("Rejected photo fetch: more than %d redirects starting at %s", maxRedirects, start);
    return null;
  }

  private static boolean isRedirect(int status) {
    return status == 301 || status == 302 || status == 303 || status == 307 || status == 308;
  }

  /** Resolves a host name to all of its addresses. Seam for tests; production uses DNS. */
  @FunctionalInterface
  interface HostResolver {
    InetAddress[] resolve(String host) throws UnknownHostException;
  }

  /**
   * Accepts only HTTPS URLs on an allow-listed host whose every resolved address is public.
   *
   * <p>Residual risk (DNS rebinding): the JDK HttpClient resolves the host again when it connects,
   * so the address validated here is not pinned for the connection. Pinning is not done because the
   * client has no per-request resolver, and connecting to a raw IP would break TLS SNI and hostname
   * verification. The gap is narrowed by (1) the host allow-list, which restricts targets to a few
   * public CDNs whose DNS an attacker does not control, (2) rejecting the host when any resolved
   * address is non-public, and (3) TLS hostname verification, which an internal service reached via
   * rebinding fails unless it holds a valid certificate for the allow-listed name.
   */
  static boolean isAllowedUri(URI uri, HostResolver resolver) {
    try {
      // Only HTTPS
      if (uri == null || !"https".equalsIgnoreCase(uri.getScheme())) {
        Log.warnf("Rejected non-HTTPS URL: %s", uri);
        return false;
      }

      String host = uri.getHost();
      if (host == null) {
        return false;
      }

      // Check whitelist
      if (!ALLOWED_PHOTO_DOMAINS.contains(host.toLowerCase(Locale.ROOT))) {
        Log.warnf("Rejected URL from non-whitelisted domain: %s", host);
        return false;
      }

      // Reject the host if any resolved address is non-public
      InetAddress[] addresses = resolver.resolve(host);
      if (addresses == null || addresses.length == 0) {
        return false;
      }
      for (InetAddress addr : addresses) {
        if (isBlockedAddress(addr)) {
          Log.warnf("Rejected non-public IP address %s for host %s", addr.getHostAddress(), host);
          return false;
        }
      }

      return true;

    } catch (Exception e) {
      Log.warnf(e, "Error validating URL: %s", uri);
      return false;
    }
  }

  /**
   * Returns {@code true} for any address that is not public unicast: unspecified, loopback, private
   * (RFC 1918), link-local (169.254.0.0/16, fe80::/10), CGNAT (100.64.0.0/10), IPv6 unique-local
   * (fc00::/7) and deprecated site-local (fec0::/10), multicast, other reserved IPv4 ranges, and
   * IPv4-mapped or IPv4-compatible IPv6 addresses.
   */
  static boolean isBlockedAddress(InetAddress addr) {
    if (addr == null) {
      return true;
    }
    if (addr.isAnyLocalAddress()
        || addr.isLoopbackAddress()
        || addr.isLinkLocalAddress()
        || addr.isSiteLocalAddress()
        || addr.isMulticastAddress()) {
      return true;
    }
    byte[] b = addr.getAddress();
    if (addr instanceof Inet4Address) {
      return isBlockedIpv4(b);
    }
    if (addr instanceof Inet6Address) {
      // IPv4-mapped (::ffff:0:0/96) and IPv4-compatible (::/96) forms embed an IPv4 address and
      // are never needed to reach the allow-listed CDNs, so refuse them outright.
      boolean firstTenZero = true;
      for (int i = 0; i < 10; i++) {
        if (b[i] != 0) {
          firstTenZero = false;
          break;
        }
      }
      if (firstTenZero
          && ((b[10] == (byte) 0xff && b[11] == (byte) 0xff) || (b[10] | b[11]) == 0)) {
        return true;
      }
      // Unique local fc00::/7
      return (b[0] & 0xfe) == 0xfc;
    }
    return true;
  }

  private static boolean isBlockedIpv4(byte[] b) {
    int b0 = b[0] & 0xff;
    int b1 = b[1] & 0xff;
    int b2 = b[2] & 0xff;
    return b0 == 0 // 0.0.0.0/8 "this network"
        || b0 == 10 // 10.0.0.0/8
        || b0 == 127 // 127.0.0.0/8
        || (b0 == 100 && (b1 & 0xc0) == 64) // 100.64.0.0/10 CGNAT
        || (b0 == 169 && b1 == 254) // 169.254.0.0/16 link-local, cloud metadata
        || (b0 == 172 && (b1 & 0xf0) == 16) // 172.16.0.0/12
        || (b0 == 192 && b1 == 168) // 192.168.0.0/16
        || (b0 == 192 && b1 == 0 && b2 == 0) // 192.0.0.0/24 IETF protocol assignments
        || (b0 == 198 && (b1 & 0xfe) == 18) // 198.18.0.0/15 benchmarking
        || b0 >= 224; // 224.0.0.0/4 multicast, 240.0.0.0/4 reserved, broadcast
  }

  private static void deleteQuietly(Path file) {
    if (file == null) {
      return;
    }
    try {
      Files.deleteIfExists(file);
    } catch (IOException e) {
      Log.debugf(e, "Could not delete temp file %s", file);
    }
  }

  private boolean isValidImage(Path file) {
    try {
      byte[] header = Files.readAllBytes(file);
      if (header.length < 12) {
        return false;
      }

      // PNG: 89 50 4E 47 0D 0A 1A 0A
      if (header[0] == (byte) 0x89 && header[1] == 0x50 && header[2] == 0x4E && header[3] == 0x47) {
        return true;
      }

      // JPEG: FF D8 FF
      if (header[0] == (byte) 0xFF && header[1] == (byte) 0xD8 && header[2] == (byte) 0xFF) {
        return true;
      }

      // WebP: RIFF ... WEBP
      if (header[0] == 0x52
          && header[1] == 0x49
          && header[2] == 0x46
          && header[3] == 0x46
          && header[8] == 0x57
          && header[9] == 0x45
          && header[10] == 0x42
          && header[11] == 0x50) {
        return true;
      }

      return false;

    } catch (Exception e) {
      Log.warnf(e, "Error validating image file: %s", file);
      return false;
    }
  }

  private void optimizeImage(Path source, Path target) throws IOException {
    Thumbnails.of(source.toFile())
        .size(maxDimension, maxDimension)
        .outputFormat("jpg")
        .outputQuality(quality)
        .toFile(target.toFile());
  }

  private PhotoResult generateDefaultAvatar(String name) {
    String initials = getInitials(name);
    String color = getColorFromName(name);

    String svg =
        String.format(
            """
        <svg width="400" height="400" xmlns="http://www.w3.org/2000/svg">
          <rect width="400" height="400" fill="%s"/>
          <text x="50%%" y="50%%" text-anchor="middle" dy=".35em"
                font-family="Arial, sans-serif" font-size="160" fill="white"
                font-weight="bold">%s</text>
        </svg>
        """,
            color, initials);

    try {
      Path tempFile = Files.createTempFile("avatar_default_", ".svg");
      Files.writeString(tempFile, svg);
      String etag = "\"default-" + name.hashCode() + "\"";
      return new PhotoResult(tempFile, "image/svg+xml", etag);
    } catch (IOException e) {
      Log.errorf(e, "Error generating default avatar for %s", name);
      return null;
    }
  }

  private String getInitials(String name) {
    if (name == null || name.isBlank()) {
      return "?";
    }

    String[] parts = name.trim().split("\\s+");
    if (parts.length == 1) {
      return parts[0].substring(0, Math.min(2, parts[0].length())).toUpperCase();
    }

    return (parts[0].substring(0, 1) + parts[parts.length - 1].substring(0, 1)).toUpperCase();
  }

  private String getColorFromName(String name) {
    String[] colors = {
      "#E91E63", "#9C27B0", "#673AB7", "#3F51B5", "#2196F3",
      "#00BCD4", "#009688", "#4CAF50", "#FF9800", "#FF5722"
    };

    int hash = Math.abs(name.hashCode());
    return colors[hash % colors.length];
  }

  private String hashUrl(String url) {
    try {
      MessageDigest digest = MessageDigest.getInstance("SHA-256");
      byte[] hash = digest.digest(url.getBytes());
      return HexFormat.of().formatHex(hash).substring(0, 16);
    } catch (Exception e) {
      return Integer.toHexString(url.hashCode());
    }
  }

  private String generateETag(Path file) {
    try {
      long size = Files.size(file);
      long lastModified = Files.getLastModifiedTime(file).toMillis();
      return "\"" + Long.toHexString(size) + "-" + Long.toHexString(lastModified) + "\"";
    } catch (IOException e) {
      return "\"" + System.currentTimeMillis() + "\"";
    }
  }

  private Path getCacheDir() {
    return Paths.get(dataDirPath).resolve("uploads").resolve("speakers").resolve("cache");
  }

  public void cleanExpiredCache() {
    if (!cacheEnabled) {
      return;
    }

    try {
      Path cacheDir = getCacheDir();
      if (!Files.exists(cacheDir)) {
        return;
      }

      int cleaned = 0;
      var files = Files.list(cacheDir).filter(f -> f.toString().endsWith(".meta")).toList();

      for (Path metaFile : files) {
        try {
          String content = Files.readString(metaFile);
          String[] parts = content.split("\n");
          if (parts.length >= 2) {
            Instant fetchedAt = Instant.parse(parts[1]);
            long daysSinceFetch = Duration.between(fetchedAt, Instant.now()).toDays();

            if (daysSinceFetch > cacheTtlDays) {
              String baseName = metaFile.getFileName().toString().replace(".meta", "");
              Path imageFile = safeResolve(cacheDir, baseName + ".jpg");

              Files.deleteIfExists(metaFile);
              Files.deleteIfExists(imageFile);
              cleaned++;
            }
          }
        } catch (Exception e) {
          Log.warnf(e, "Error processing cache file %s", metaFile);
        }
      }

      if (cleaned > 0) {
        Log.infof("accion=limpieza_cache_fotos archivos_eliminados=%d", cleaned);
      }

    } catch (Exception e) {
      Log.errorf(e, "Error cleaning expired cache");
    }
  }

  private static Path safeResolve(Path base, String child) {
    Path resolved = base.resolve(child).normalize();
    if (!resolved.startsWith(base.normalize())) {
      throw new SecurityException("Path traversal detected: " + child);
    }
    return resolved;
  }
}
