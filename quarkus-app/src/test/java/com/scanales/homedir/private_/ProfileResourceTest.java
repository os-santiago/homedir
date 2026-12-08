package com.scanales.homedir.private_;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.*;
import static org.junit.jupiter.api.Assertions.*;

import com.scanales.homedir.challenges.ChallengeService;
import com.scanales.homedir.community.CommunityBoardService;
import com.scanales.homedir.model.GamificationActivity;
import com.scanales.homedir.model.QuestClass;
import com.scanales.homedir.model.UserProfile;
import com.scanales.homedir.service.UserProfileService;
import io.quarkus.security.identity.SecurityIdentity;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.security.TestSecurity;
import jakarta.inject.Inject;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

@QuarkusTest
@TestSecurity(
    user = "user@example.com",
    roles = {"user"})
public class ProfileResourceTest {

  @Inject UserProfileService userProfiles;
  @Inject CommunityBoardService boardService;
  @Inject ChallengeService challengeService;

  @Inject SecurityIdentity securityIdentity;

  @BeforeEach
  void setup() throws Exception {
    challengeService.resetForTests();
    userProfiles.upsert(currentUserEmail(), currentUserEmail(), currentUserEmail());
    userProfiles.updateLocale(currentUserEmail(), "en");
    userProfiles.linkGithub(
        currentUserEmail(),
        "Current User",
        currentUserEmail(),
        new UserProfile.GithubAccount(
            "current-user",
            "https://github.com/current-user",
            "https://avatars.githubusercontent.com/u/101",
            "101",
            Instant.now()));
    challengeService.recordActivity(currentUserEmail(), GamificationActivity.COMMUNITY_VOTE);
    Path discordFile =
        Path.of(System.getProperty("homedir.data.dir"), "community", "board", "discord-users.yml");
    Files.createDirectories(discordFile.getParent());
    Files.writeString(
        discordFile,
        """
        members:
          - id: discord-claim-001
            display_name: Claimed Discord User
            handle: claimed_discord#1001
            avatar_url: https://cdn.discordapp.com/avatars/claim-001.png
          - id: discord-claim-002
            display_name: Claimed Discord User Two
            handle: claimed_discord_two#1002
            avatar_url: https://cdn.discordapp.com/avatars/claim-002.png
        """);
    boardService.resetDiscordCacheForTests();
  }

  @Test
  public void currentUserEmailDefaultsToPrincipalName() {
    assertEquals(securityIdentity.getPrincipal().getName(), currentUserEmail());
  }

  @Test
  public void linkDiscordManualClaimIsRejectedAndRequiresOauth() {
    given()
        .redirects()
        .follow(false)
        .contentType("application/x-www-form-urlencoded")
        .formParam("discordId", "discord-claim-001")
        .formParam("redirect", "/private/profile")
        .when()
        .post("/private/profile/link-discord")
        .then()
        .statusCode(303)
        .header("Location", containsString("discordError=oauth_required"));

    UserProfile profile = userProfiles.find(currentUserEmail()).orElse(null);
    if (profile != null) {
      assertNull(profile.getDiscord());
    }
  }

  @Test
  public void linkDiscordManualClaimDoesNotOverrideExistingClaims() {
    userProfiles.linkDiscord(
        "other.member@example.com",
        "Other Member",
        "other.member@example.com",
        new UserProfile.DiscordAccount(
            "discord-claim-002",
            "claimed_discord_two#1002",
            "https://discord.com/users/discord-claim-002",
            null,
            Instant.now()));

    given()
        .redirects()
        .follow(false)
        .contentType("application/x-www-form-urlencoded")
        .formParam("discordId", "discord-claim-002")
        .formParam("redirect", "/private/profile")
        .when()
        .post("/private/profile/link-discord")
        .then()
        .statusCode(303)
        .header("Location", containsString("discordError=oauth_required"));

    UserProfile other = userProfiles.find("other.member@example.com").orElseThrow();
    assertNotNull(other.getDiscord());
    assertEquals("discord-claim-002", other.getDiscord().id());
  }

  @Test
  public void unlinkDiscordRemovesClaim() {
    userProfiles.linkDiscord(
        currentUserEmail(),
        "Current User",
        currentUserEmail(),
        new UserProfile.DiscordAccount(
            "discord-claim-001",
            "claimed_discord#1001",
            "https://discord.com/users/discord-claim-001",
            null,
            Instant.now()));

    given()
        .redirects()
        .follow(false)
        .contentType("application/x-www-form-urlencoded")
        .formParam("redirect", "/private/profile")
        .when()
        .post("/private/profile/unlink-discord")
        .then()
        .statusCode(303)
        .header("Location", containsString("/private/profile?discordUnlinked=1"));

    UserProfile profile = userProfiles.find(currentUserEmail()).orElseThrow();
    assertNull(profile.getDiscord());
  }

  @Test
  public void updateLocalePersistsProfilePreferenceAndSetsLocaleCookie() {
    userProfiles.upsert(currentUserEmail(), currentUserEmail(), currentUserEmail());

    given()
        .redirects()
        .follow(false)
        .contentType("application/x-www-form-urlencoded")
        .formParam("locale", "en")
        .formParam("redirect", "/comunidad")
        .when()
        .post("/private/profile/update-locale")
        .then()
        .statusCode(303)
        .header("Location", endsWith("/comunidad"))
        .header("Set-Cookie", containsString("QP_LOCALE=en"));

    UserProfile profile = userProfiles.find(currentUserEmail()).orElseThrow();
    assertEquals("en", profile.getPreferredLocale());
  }

  @Test
  public void updateLocaleFallsBackToSpanishWhenLocaleIsUnsupported() {
    userProfiles.upsert(currentUserEmail(), currentUserEmail(), currentUserEmail());

    given()
        .redirects()
        .follow(false)
        .contentType("application/x-www-form-urlencoded")
        .formParam("locale", "fr")
        .formParam("redirect", "/private/profile")
        .when()
        .post("/private/profile/update-locale")
        .then()
        .statusCode(303)
        .header("Location", endsWith("/private/profile"))
        .header("Set-Cookie", containsString("QP_LOCALE=es"));

    UserProfile profile = userProfiles.find(currentUserEmail()).orElseThrow();
    assertEquals("es", profile.getPreferredLocale());
  }

  @Test
  public void profileShowsClassMomentumAndNoManualClassForm() {
    userProfiles.addXp(currentUserEmail(), 20, "Test scientist progress", QuestClass.SCIENTIST);

    given()
        .header("Accept-Language", "en")
        .when()
        .get("/private/profile")
        .then()
        .statusCode(200)
        .body(anyOf(containsString("Activity to class map"), containsString("Mapa actividad")))
        .body(containsString("/notifications/center"))
        .body(containsString("/private/profile/catalog#"))
        .body(not(containsString("/private/profile/update-class")));
  }

  @Test
  public void profileShowsChallengesPanelAndProgress() {
    userProfiles.updateLocale(currentUserEmail(), "en");
    given()
        .header("Accept-Language", "en")
        .when()
        .get("/private/profile")
        .then()
        .statusCode(200)
        .body(containsString("data-profile-nav=\"challenges-panel\""))
        .body(containsString("My challenges"))
        .body(containsString("Community Scout"))
        .body(containsString("Open Source Identity"))
        .body(containsString("Open Community Picks"))
        .body(not(containsString("Event Explorer")));
  }

  @Test
  public void profileNoLongerShowsEventPanels() {
    given()
        .header("Accept-Language", "en")
        .when()
        .get("/private/profile")
        .then()
        .statusCode(200)
        .body(not(containsString("data-profile-nav=\"cfp-panel\"")))
        .body(not(containsString("data-profile-nav=\"speaker-panel\"")))
        .body(not(containsString("data-profile-nav=\"volunteer-panel\"")))
        .body(not(containsString("data-profile-nav=\"agenda-panel\"")))
        .body(not(containsString("href=\"/eventos\"")));
  }

  @Test
  public void removedTalkScheduleEndpointsAreGone() {
    given()
        .header("Accept", "application/json")
        .header("Content-Type", "application/json")
        .body("{}")
        .when()
        .post("/private/profile/add/t1")
        .then()
        .statusCode(anyOf(is(404), is(405)));
  }

  @Test
  public void profileShowsHeaderGithubLinkUsingSupportedStartRouteWhenAccountIsNotLinked() {
    UserProfile profile = userProfiles.find(currentUserEmail()).orElseThrow();
    profile.setGithub(null);
    userProfiles.update(profile);

    given()
        .header("Accept-Language", "en")
        .when()
        .get("/private/profile")
        .then()
        .statusCode(200)
        .body(containsString("/private/github/start?redirect=/private/profile"))
        .body(not(containsString("/private/github/connect")));
  }

  @Test
  public void legacyGithubConnectRouteRedirectsInsteadOfReturningNotFound() {
    given()
        .redirects()
        .follow(false)
        .when()
        .get("/private/github/connect")
        .then()
        .statusCode(303)
        .header("Location", containsString("/private/profile?githubConfig=missing"));
  }

  @Test
  public void economyCatalogPageLoadsWithPreviewAnchors() {
    given()
        .when()
        .get("/private/profile/catalog")
        .then()
        .statusCode(200)
        .body(containsString("id=\"profile-glow\""))
        .body(containsString("id=\"community-spotlight\""))
        .body(containsString("id=\"event-fast-pass\""))
        .body(containsString("id=\"architect-badge\""))
        .body(containsString("hd-catalog-compare"))
        .body(containsString("hd-catalog-compare-label"))
        .body(containsString("/private/profile#economy-panel"));
  }

  @Test
  public void economyCatalogPageDefaultsToEnglishWithoutLocaleState() {
    given()
        .when()
        .get("/private/profile/catalog")
        .then()
        .statusCode(200)
        .body(containsString("Economy catalog"));
  }

  @Test
  public void economyStoreScriptKnowsAboutOwnedItems() {
    given()
        .header("Accept-Language", "en")
        .when()
        .get("/private/profile")
        .then()
        .statusCode(200)
        .body(containsString("acquired: 'Acquired'"))
        .body(containsString("owned_quantity || item.quantity_owned"))
        .body(containsString("alreadyOwned ? economyText.acquired : economyText.buy"));
  }

  @Test
  public void profileHistoryLoadsInBatchesOfTenWithSafeWindowCap() {
    String userId = currentUserEmail();
    for (int i = 1; i <= 130; i++) {
      userProfiles.addXp(userId, 1, "History item " + i);
    }

    given()
        .when()
        .get("/private/profile")
        .then()
        .statusCode(200)
        .body(
            anyOf(
                containsString("Load 10 older entries"),
                containsString("Cargar 10 registros anteriores")))
        .body(containsString("historyLimit=20"));

    given()
        .when()
        .get("/private/profile?historyLimit=200")
        .then()
        .statusCode(200)
        .body(
            anyOf(
                containsString("Showing up to 100 recent entries for safety."),
                containsString("Mostrando hasta 100 registros recientes por seguridad.")));
  }

  @Test
  public void profileShowsHybridClassWhenTopMomentumIsClose() {
    String userId = currentUserEmail();
    UserProfile profile = userProfiles.upsert(userId, userId, userId);
    java.util.EnumMap<QuestClass, Integer> classXp = new java.util.EnumMap<>(QuestClass.class);
    classXp.put(QuestClass.SCIENTIST, 15);
    classXp.put(QuestClass.MAGE, 14);
    classXp.put(QuestClass.ENGINEER, 5);
    classXp.put(QuestClass.WARRIOR, 0);
    profile.setClassXp(classXp);
    profile.setCurrentXp(34);
    userProfiles.update(profile);

    given()
        .when()
        .get("/private/profile")
        .then()
        .statusCode(200)
        .body(containsString("Most active profile: Hybrid (Scientist + Mage)"));
  }

  @Test
  public void profileHandlesEmptyOrMissingNameClaimGracefully() {
    // This test verifies the fix for issue where users with empty/null name claims
    // would get a 500 error on /private/profile due to substring(0,1) on empty string
    // Note: This test relies on the fallback chain: name → email → "User"
    // When the OIDC provider returns null/empty name, the code falls back gracefully
    String userId = currentUserEmail();
    UserProfile profile = userProfiles.upsert(userId, "", userId); // Empty name
    profile.setName(""); // Explicitly set empty name
    userProfiles.update(profile);

    given()
        .header("Accept-Language", "en")
        .when()
        .get("/private/profile")
        .then()
        .statusCode(200)
        .body(containsString("data-profile-nav=\"overview-panel\""));
  }

  @Test
  public void profileAvatarRendersFallbackMarkup() {
    // setup() links GitHub with an avatar, so the spotlight <img> must include
    // the fallback hooks used by the JS onerror handler (issue #1485).
    given()
        .when()
        .get("/private/profile")
        .then()
        .statusCode(200)
        .body(containsString("data-hd-avatar-img"))
        .body(containsString("hd-profile-avatar-fallback"))
        .body(containsString("hd-avatar-fallback-hidden"));
  }

  @Test
  public void headerActionsUseCanonicalButtonStyles() {
    // Refresh and logout must use the standard button system (issue #1466),
    // not the legacy hd-btn classes.
    String html =
        given()
            .header("Accept-Language", "en")
            .when()
            .get("/private/profile")
            .then()
            .statusCode(200)
            .extract()
            .asString();
    assertTrue(
        html.contains("class=\"btn btn--primary\" href=\"/private/profile\""),
        "Refresh button should use btn btn--primary");
    assertTrue(
        html.contains("class=\"btn btn--secondary\" href=\"/logout\""),
        "Logout button should use btn btn--secondary");
  }

  private String currentUserEmail() {
    Object emailAttr = securityIdentity.getAttribute("email");
    if (emailAttr != null && !emailAttr.toString().isBlank()) {
      return emailAttr.toString();
    }
    return securityIdentity.getPrincipal().getName();
  }
}
