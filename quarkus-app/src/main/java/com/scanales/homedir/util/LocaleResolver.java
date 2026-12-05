package com.scanales.homedir.util;

import com.scanales.homedir.model.UserProfile;
import com.scanales.homedir.service.UserProfileService;
import io.quarkus.security.identity.SecurityIdentity;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Single source of truth for resolving the active UI locale.
 *
 * <p>Both {@link TemplateLocaleUtil} and {@code LocaleResponseFilter} resolve through this class so
 * they can never disagree (epic #1267, "duplicate locale resolution").
 *
 * <p>Precedence, highest first:
 *
 * <ol>
 *   <li>the authenticated user's saved preference
 *   <li>the {@code QP_LOCALE} cookie
 *   <li>the {@code Accept-Language} header
 *   <li>{@code en}
 * </ol>
 */
public final class LocaleResolver {

  public static final Set<String> SUPPORTED_LANGS = Set.of("en", "es");
  public static final String DEFAULT_LANG = "en";
  public static final String COOKIE_NAME = "QP_LOCALE";

  private LocaleResolver() {}

  public static String resolve(
      String profileLocale, String cookieLocale, List<Locale> acceptableLanguages) {
    String normalized = normalizeOrNull(profileLocale);
    if (normalized != null) {
      return normalized;
    }
    normalized = normalizeOrNull(cookieLocale);
    if (normalized != null) {
      return normalized;
    }
    normalized = normalizeFromAcceptable(acceptableLanguages);
    return normalized != null ? normalized : DEFAULT_LANG;
  }

  /** Returns the saved locale of the authenticated user, or {@code null} when there is none. */
  public static String profileLocale(SecurityIdentity identity, UserProfileService userProfiles) {
    if (identity == null || identity.isAnonymous() || userProfiles == null) {
      return null;
    }
    String userId = AdminUtils.getClaim(identity, "email");
    if (userId == null || userId.isBlank()) {
      userId = identity.getPrincipal() != null ? identity.getPrincipal().getName() : null;
    }
    if (userId == null || userId.isBlank()) {
      return null;
    }
    return userProfiles
        .find(userId.toLowerCase(Locale.ROOT))
        .map(UserProfile::getPreferredLocale)
        .orElse(null);
  }

  public static String normalizeOrNull(String localeCode) {
    if (localeCode == null || localeCode.isBlank()) {
      return null;
    }
    String normalized = localeCode.trim().toLowerCase(Locale.ROOT);
    int dash = normalized.indexOf('-');
    if (dash >= 0) {
      normalized = normalized.substring(0, dash);
    }
    return SUPPORTED_LANGS.contains(normalized) ? normalized : null;
  }

  private static String normalizeFromAcceptable(List<Locale> locales) {
    if (locales == null) {
      return null;
    }
    for (Locale locale : locales) {
      if (locale == null) {
        continue;
      }
      String normalized = normalizeOrNull(locale.getLanguage());
      if (normalized != null) {
        return normalized;
      }
    }
    return null;
  }
}
