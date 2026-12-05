package com.scanales.homedir.util;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.util.List;
import java.util.Locale;
import org.junit.jupiter.api.Test;

class LocaleResolverTest {

  @Test
  void profileWinsOverCookieAndHeader() {
    assertEquals("es", LocaleResolver.resolve("es", "en", List.of(Locale.forLanguageTag("en"))));
  }

  @Test
  void cookieWinsOverHeader() {
    assertEquals("en", LocaleResolver.resolve(null, "en", List.of(Locale.forLanguageTag("es"))));
  }

  @Test
  void unsupportedProfileFallsThroughToCookie() {
    assertEquals("es", LocaleResolver.resolve("fr", "es", List.of(Locale.forLanguageTag("en"))));
  }

  @Test
  void headerUsedWhenNoStrongerSource() {
    assertEquals(
        "es",
        LocaleResolver.resolve(
            null, null, List.of(Locale.forLanguageTag("fr"), Locale.forLanguageTag("es-CL"))));
  }

  @Test
  void defaultWhenNothingMatches() {
    assertEquals("en", LocaleResolver.resolve(null, null, List.of()));
    assertEquals("en", LocaleResolver.resolve(null, "  ", null));
  }

  @Test
  void normalizeOrNullEnforcesSupportedLanguages() {
    assertEquals("en", LocaleResolver.normalizeOrNull("EN"));
    assertEquals("es", LocaleResolver.normalizeOrNull("es-ES"));
    assertNull(LocaleResolver.normalizeOrNull("fr"));
    assertNull(LocaleResolver.normalizeOrNull(""));
    assertNull(LocaleResolver.normalizeOrNull(null));
  }

  @Test
  void profileLocaleIsNullWithoutIdentity() {
    assertNull(LocaleResolver.profileLocale(null, null));
  }
}
