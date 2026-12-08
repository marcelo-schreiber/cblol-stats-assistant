package com.cblolanalista.leaguepedia;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * Talks to the real Leaguepedia. Off by default (no network in the normal build); run with {@code
 * ./mvnw verify -Dleaguepedia.live=true}. Uses the bot password from the environment or .env.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@EnabledIfSystemProperty(named = "leaguepedia.live", matches = "true")
class LeaguepediaLiveIT {

  private static final String MATCH_PAGE = "V5 data:LOLTMNT01 191597";

  @TempDir static Path cacheDir;

  @DynamicPropertySource
  static void freshCache(DynamicPropertyRegistry registry) {
    registry.add("leaguepedia.cache-dir", () -> cacheDir.toString());
  }

  @Autowired LeaguepediaClient client;
  @Autowired MediaWikiApi api;
  @Autowired LeaguepediaProperties properties;

  @Test
  void readsLtaSouthTournamentsAndAMatchJson() {
    List<Map<String, String>> tournaments =
        client.cargoQuery(
            CargoQuery.from("Tournaments", "Name, OverviewPage")
                .withWhere("OverviewPage LIKE 'LTA South/2025 Season/%'")
                .withOrderBy("OverviewPage"));
    Map<String, String> pages = client.fetchPages(List.of(MATCH_PAGE));

    assertThat(api.isLoggedIn()).isEqualTo(properties.hasCredentials());
    assertThat(tournaments)
        .extracting(row -> row.get("OverviewPage"))
        .contains(
            "LTA South/2025 Season/Split 1",
            "LTA South/2025 Season/Split 2",
            "LTA South/2025 Season/Split 2 Playoffs",
            "LTA South/2025 Season/Split 3");
    assertThat(pages.get(MATCH_PAGE)).contains("\"firstBloodKill\"");
  }
}
