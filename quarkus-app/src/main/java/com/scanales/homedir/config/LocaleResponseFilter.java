package com.scanales.homedir.config;

import com.scanales.homedir.service.UserProfileService;
import com.scanales.homedir.util.LocaleResolver;
import io.quarkus.qute.TemplateInstance;
import io.quarkus.security.identity.SecurityIdentity;
import jakarta.inject.Inject;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.container.ContainerResponseContext;
import jakarta.ws.rs.core.Cookie;
import jakarta.ws.rs.ext.Provider;
import java.util.Locale;
import org.jboss.resteasy.reactive.server.ServerResponseFilter;

@Provider
public class LocaleResponseFilter {

  @Inject SecurityIdentity identity;

  @Inject UserProfileService userProfiles;

  @ServerResponseFilter
  public void filter(
      ContainerRequestContext requestContext, ContainerResponseContext responseContext) {
    if (responseContext.getEntity() instanceof TemplateInstance instance) {
      String localeCode = resolveLocaleCode(requestContext);
      Locale locale = Locale.forLanguageTag(localeCode);
      instance.setLocale(locale);
      instance.data("resolvedLocaleCode", localeCode);
      instance.data("locale", locale);
    }
  }

  private String resolveLocaleCode(ContainerRequestContext requestContext) {
    Cookie localeCookie = requestContext.getCookies().get(LocaleResolver.COOKIE_NAME);
    return LocaleResolver.resolve(
        LocaleResolver.profileLocale(identity, userProfiles),
        localeCookie != null ? localeCookie.getValue() : null,
        requestContext.getAcceptableLanguages());
  }
}
