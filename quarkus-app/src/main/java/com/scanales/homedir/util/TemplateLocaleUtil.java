package com.scanales.homedir.util;

import com.scanales.homedir.service.UserProfileService;
import io.quarkus.arc.Arc;
import io.quarkus.qute.TemplateInstance;
import io.quarkus.security.identity.SecurityIdentity;
import jakarta.ws.rs.core.HttpHeaders;
import java.util.List;
import java.util.Locale;

public final class TemplateLocaleUtil {

  private TemplateLocaleUtil() {}

  public static TemplateInstance apply(TemplateInstance templateInstance, String localeCode) {
    return apply(templateInstance, localeCode, resolveCurrentHeaders());
  }

  public static TemplateInstance apply(
      TemplateInstance templateInstance, String localeCode, HttpHeaders headers) {
    String normalized = resolve(localeCode, headers);
    Locale locale = Locale.forLanguageTag(normalized);
    return templateInstance
        .setLocale(locale)
        .data("resolvedLocaleCode", normalized)
        .data("locale", locale);
  }

  public static String resolve(String localeCode, HttpHeaders headers) {
    return LocaleResolver.resolve(
        currentProfileLocale(),
        localeCode,
        headers != null ? headers.getAcceptableLanguages() : List.of());
  }

  public static String normalize(String localeCode) {
    String normalized = LocaleResolver.normalizeOrNull(localeCode);
    return normalized != null ? normalized : LocaleResolver.DEFAULT_LANG;
  }

  private static String currentProfileLocale() {
    try {
      SecurityIdentity identity = Arc.container().instance(SecurityIdentity.class).get();
      UserProfileService userProfiles = Arc.container().instance(UserProfileService.class).get();
      return LocaleResolver.profileLocale(identity, userProfiles);
    } catch (Exception ignored) {
      return null;
    }
  }

  private static HttpHeaders resolveCurrentHeaders() {
    try {
      return Arc.container().instance(HttpHeaders.class).get();
    } catch (Exception ignored) {
      return null;
    }
  }
}
