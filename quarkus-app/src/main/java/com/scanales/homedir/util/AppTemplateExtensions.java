package com.scanales.homedir.util;

import com.scanales.homedir.security.CspService;
import io.quarkus.arc.Arc;
import io.quarkus.arc.InstanceHandle;
import io.quarkus.qute.TemplateExtension;
import io.quarkus.security.identity.SecurityIdentity;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Properties;
import java.util.regex.Pattern;
import org.eclipse.microprofile.config.Config;
import org.eclipse.microprofile.config.ConfigProvider;

@TemplateExtension(namespace = "app")
public class AppTemplateExtensions {

  public static int currentYear() {
    return LocalDate.now().getYear();
  }

  public static String version() {
    try {
      Config config = ConfigProvider.getConfig();
      return config.getOptionalValue("quarkus.application.version", String.class).orElse("dev");
    } catch (Exception e) {
      return "dev";
    }
  }

  public static String gitCommit() {
    return gitProperties().getProperty("git.commit.id.abbrev", "dev");
  }

  public static String publicUrl() {
    return ConfigProvider.getConfig()
        .getOptionalValue("homedir.public-url", String.class)
        .orElse("http://localhost:8080");
  }

  public static String defaultOgImage() {
    return ConfigProvider.getConfig()
        .getOptionalValue("homedir.og-image.default-url", String.class)
        .orElse("/images/og-default.png");
  }

  /** Per-request CSP nonce for inline <script> tags. See issue #1029. */
  public static String cspNonce() {
    CspService csp = getBean(CspService.class);
    return csp == null ? "" : csp.getNonce();
  }

  public static boolean isAuthenticated() {
    SecurityIdentity identity = resolveIdentity();
    return identity != null && !identity.isAnonymous();
  }

  public static boolean isAdmin() {
    return AdminUtils.isAdmin(resolveIdentity());
  }

  /** Returns the display name of the authenticated user or {@code null}. */
  public static String userName() {
    SecurityIdentity identity = resolveIdentity();
    if (identity == null || identity.isAnonymous()) {
      return null;
    }
    String name = AdminUtils.getClaim(identity, "name");
    if (name == null || name.isBlank()) {
      java.security.Principal principal = identity.getPrincipal();
      name = principal != null ? principal.getName() : null;
    }
    return name;
  }

  /** Returns the avatar URL of the authenticated user if available. */
  public static String userAvatar() {
    SecurityIdentity identity = resolveIdentity();
    if (identity == null || identity.isAnonymous()) {
      return null;
    }
    return AdminUtils.getClaim(identity, "picture");
  }

  /** Simple URL validation for http/https links. */
  public static boolean validUrl(String url) {
    if (url == null || url.isBlank()) {
      return false;
    }
    if (url.startsWith("/")) {
      return true;
    }
    try {
      URI uri = new URI(url);
      String scheme = uri.getScheme();
      return scheme != null && (scheme.equals("http") || scheme.equals("https"));
    } catch (Exception e) {
      return false;
    }
  }

  /** Basic email validation. */
  private static final Pattern EMAIL_PATTERN =
      Pattern.compile("^[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}$");

  public static boolean validEmail(String email) {
    return email != null && EMAIL_PATTERN.matcher(email).matches();
  }

  /** List of common time zones for event selection. */
  public static List<String> commonTimezones() {
    return List.of(
        "UTC",
        "America/Los_Angeles",
        "America/New_York",
        "America/Mexico_City",
        "America/Sao_Paulo",
        "America/Argentina/Buenos_Aires",
        "America/Bogota",
        "America/Santiago",
        "Europe/London",
        "Europe/Madrid",
        "Europe/Paris",
        "Asia/Tokyo",
        "Asia/Hong_Kong",
        "Asia/Kolkata",
        "Australia/Sydney");
  }

  /** Returns the standard UTC offset of the given time zone, e.g. "UTC-4". */
  public static String zoneDetail(String zoneId) {
    try {
      ZoneOffset offset = ZoneId.of(zoneId).getRules().getStandardOffset(Instant.now());
      int totalSeconds = offset.getTotalSeconds();
      if (totalSeconds == 0) {
        return "UTC";
      }
      int hours = totalSeconds / 3600;
      int minutes = Math.abs((totalSeconds / 60) % 60);
      if (minutes == 0) {
        return String.format("UTC%+d", hours);
      }
      return String.format("UTC%+d:%02d", hours, minutes);
    } catch (Exception e) {
      return "UTC";
    }
  }

  private static SecurityIdentity resolveIdentity() {
    return getBean(SecurityIdentity.class);
  }

  private static <T> T getBean(Class<T> type) {
    try {
      var container = Arc.container();
      if (container == null) {
        return null;
      }
      InstanceHandle<T> handle = container.instance(type);
      if (handle == null || !handle.isAvailable()) {
        return null;
      }
      return handle.get();
    } catch (IllegalStateException e) {
      return null;
    }
  }

  private static volatile Properties gitProperties;

  private static Properties gitProperties() {
    if (gitProperties != null) {
      return gitProperties;
    }
    synchronized (AppTemplateExtensions.class) {
      if (gitProperties != null) {
        return gitProperties;
      }
      Properties loaded = new Properties();
      try (InputStream is = AppTemplateExtensions.class.getResourceAsStream("/git.properties")) {
        if (is != null) {
          loaded.load(is);
        }
      } catch (IOException ignored) {
        // Fall back to defaults when git metadata is unavailable.
      }
      gitProperties = loaded;
      return gitProperties;
    }
  }
}
