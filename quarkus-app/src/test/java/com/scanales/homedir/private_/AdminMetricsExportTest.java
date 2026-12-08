package com.scanales.homedir.private_;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.scanales.homedir.service.UsageMetricsService;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.security.TestSecurity;
import jakarta.inject.Inject;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Tests for the CSV export in {@link AdminMetricsResource}. */
@QuarkusTest
public class AdminMetricsExportTest {

  @Inject UsageMetricsService metrics;

  @BeforeEach
  void setUp() {
    metrics.reset();
    // The test profile caps the metrics buffer at two writes (metrics.buffer.max-size=2).
    metrics.recordCta("releases", "UTC");
    metrics.recordCta("kofi", "UTC");
  }

  @Test
  @TestSecurity(user = "sergio.canales.e@gmail.com")
  public void exportDefaultsToDailyCtaTable() {
    String csv =
        given()
            .when()
            .get("/private/admin/metrics/export")
            .then()
            .statusCode(200)
            .extract()
            .asString();

    List<String> lines = Arrays.stream(csv.split("\\R")).filter(l -> !l.isBlank()).toList();
    assertEquals("Fecha,Releases,Issues,Ko-fi,Total", lines.get(0));
    assertEquals(2, lines.size(), csv);
    String today = LocalDate.now(ZoneOffset.UTC).toString();
    assertEquals(today + ",1,0,1,2", lines.get(1));
  }

  @Test
  @TestSecurity(user = "sergio.canales.e@gmail.com")
  public void exportKeepsHeaderWhenFilterMatchesNothing() {
    String csv =
        given()
            .when()
            .get("/private/admin/metrics/export?table=ctas&q=1999-01-01")
            .then()
            .statusCode(200)
            .extract()
            .asString();

    assertTrue(csv.startsWith("Fecha,Releases,Issues,Ko-fi,Total"));
    assertEquals(1, Arrays.stream(csv.split("\\R")).filter(l -> !l.isBlank()).count(), csv);
  }

  @Test
  @TestSecurity(user = "sergio.canales.e@gmail.com")
  public void exportRejectsRemovedEventTables() {
    given().when().get("/private/admin/metrics/export?table=talks").then().statusCode(400);
  }

  @Test
  @TestSecurity(user = "sergio.canales.e@gmail.com")
  public void metricsDashboardRendersWithoutEventSections() {
    String html =
        given().when().get("/private/admin/metrics").then().statusCode(200).extract().asString();
    assertTrue(html.contains("Funnel de producto"));
    assertTrue(!html.contains("Top Charlas"));
    assertTrue(!html.contains("/private/admin/metrics/registrations"));
  }
}
