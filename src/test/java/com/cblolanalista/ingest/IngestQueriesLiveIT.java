package com.cblolanalista.ingest;

import static org.assertj.core.api.Assertions.assertThat;

import com.cblolanalista.ingest.IngestQueries.NamedQuery;
import com.cblolanalista.leaguepedia.LeaguepediaClient;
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
 * Checks every ingestion query against the real Leaguepedia (field names, joins, aliases) using one
 * small tournament. Off by default; run with {@code -Dleaguepedia.live=true}.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@EnabledIfSystemProperty(named = "leaguepedia.live", matches = "true")
class IngestQueriesLiveIT {

  @TempDir static Path cacheDir;

  @DynamicPropertySource
  static void freshCache(DynamicPropertyRegistry registry) {
    registry.add("leaguepedia.cache-dir", () -> cacheDir.toString());
  }

  @Autowired LeaguepediaClient client;

  @Test
  void everyQueryRunsAndReturnsTheAliasedFields() {
    List<NamedQuery> queries =
        IngestQueries.forTournaments(List.of("LTA South/2025 Season/Split 1"));
    for (NamedQuery query : queries) {
      List<Map<String, String>> rows = client.cargoQuery(query.query());
      assertThat(rows).as(query.name()).isNotEmpty();
      assertThat(rows.get(0)).as(query.name()).doesNotContainKey("DateTime UTC");
    }
    Map<String, String> game = client.cargoQuery(queries.get(1).query()).get(0);
    assertThat(game).containsKeys("GameId", "DateTimeUTC", "NGameInMatch", "Team1Picks");

    List<Map<String, String>> teams =
        client.cargoQuery(
            IngestQueries.teams(List.of(game.get("Team1"), game.get("Team2"))).query());
    assertThat(teams).extracting(t -> t.get("OverviewPage")).contains(game.get("Team1"));

    String link = client.cargoQuery(queries.get(2).query()).get(0).get("Link");
    List<Map<String, String>> players =
        client.cargoQuery(IngestQueries.players(List.of(link)).query());
    assertThat(players).isNotEmpty();
    assertThat(players.get(0)).containsKeys("AllName", "OverviewPage", "Name", "Country");
  }
}
