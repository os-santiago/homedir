package com.scanales.homedir.public_;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.*;

import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;

@QuarkusTest
public class HealthResourceTest {

  @Test
  void healthRootReturnsAggregatedLiveness() {
    // Liveness carries no external-dependency checks (those are readiness), so
    // it answers "is the process alive" and is UP with an empty checks list.
    given()
        .when()
        .get("/health")
        .then()
        .statusCode(is(200))
        .body("status", is("UP"))
        .body("checks", empty());
  }

  @Test
  void healthReadyReturnsAggregatedReadiness() {
    given()
        .when()
        .get("/health/ready")
        .then()
        .statusCode(anyOf(is(200), is(503)))
        .body("status", anyOf(is("UP"), is("DOWN")))
        .body("checks", not(empty()));
  }

  @Test
  void readinessCheckIncludesOidc() {
    given().when().get("/health/ready").then().body("checks.name", hasItem("oidc-provider"));
  }

  @Test
  void readinessCheckIncludesPersistence() {
    given().when().get("/health/ready").then().body("checks.name", hasItem("persistence"));
  }

  @Test
  void readinessCheckIncludesDiskSpace() {
    given().when().get("/health/ready").then().body("checks.name", hasItem("disk-space"));
  }

  @Test
  void readinessCheckIncludesExternalApis() {
    given().when().get("/health/ready").then().body("checks.name", hasItem("external-apis"));
  }

  @Test
  void livenessDoesNotIncludeOidc() {
    // OIDC is an external dependency and belongs to readiness, not liveness: an
    // OIDC outage must not restart a healthy process (#1578).
    given().when().get("/health").then().body("checks.name", not(hasItem("oidc-provider")));
  }

  @Test
  void disabledOidcReportsSkippedAndUp() {
    // In the test profile quarkus.oidc.enabled=false, so the check reports UP
    // with an explicit skipped flag rather than making a network call.
    given()
        .when()
        .get("/health/ready")
        .then()
        .body("checks.find { it.name == 'oidc-provider' }.status", is("UP"))
        .body("checks.find { it.name == 'oidc-provider' }.data.skipped", is(true))
        .body("checks.find { it.name == 'oidc-provider' }.data.reason", is("oidc-disabled"));
  }

  @Test
  void publicHomeStaysUsableRegardlessOfReadinessState() {
    // AC4: the public home is server-side rendered from cached snapshots and does
    // not call external dependencies synchronously, so it must return 200 even
    // when readiness reports a failed external dependency.
    given().when().get("/health/ready").then().statusCode(anyOf(is(200), is(503)));
    given().when().get("/").then().statusCode(200);
  }
}
