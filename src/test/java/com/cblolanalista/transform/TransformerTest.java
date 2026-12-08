package com.cblolanalista.transform;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Builds the database from one real game (LOUD x paiN, LTA South 2025 Split 1, game 1). */
class TransformerTest {

  static final Path FIXTURE = Path.of("src/test/resources/fixtures/raw-mini");

  @TempDir Path dir;

  @Test
  void buildsEveryTableFromOneRealGame() throws Exception {
    Path db = dir.resolve("cblol.duckdb");

    Transformer.Report report = transform(FIXTURE, db);

    assertThat(report.warnings()).isZero();
    assertThat(report.rowCounts())
        .containsEntry("games", 1L)
        .containsEntry("teams", 2L)
        .containsEntry("players", 10L)
        .containsEntry("team_game_stats", 2L)
        .containsEntry("player_game_stats", 10L)
        .containsEntry("picks_bans", 20L)
        // 28 kills, 15 epic monsters, 15 structures, 8 turret plates.
        .containsEntry("game_events", 66L)
        // 37 complete minutes (0 to 36) x 10 players; the last frame is the game end.
        .containsEntry("player_frames", 370L)
        // 316 purchases, 4 of them undone.
        .containsEntry("item_purchases", 312L);
    assertThat(
            query(
                db,
                "SELECT g.league, g.tournament, g.split, g.playoffs, g.best_of, g.duration_seconds,"
                    + " b.name, r.name, w.name FROM games g JOIN teams b ON b.id = g.blue_team_id"
                    + " JOIN teams r ON r.id = g.red_team_id JOIN teams w ON w.id = g.winner_team_id"))
        .containsExactly(
            List.of(
                "LTA South",
                "LTA South 2025 Split 1",
                "1",
                "false",
                "3",
                "2193",
                "LOUD",
                "paiN Gaming",
                "LOUD"));
  }

  @Test
  void firstBloodRolesChampionsAndPlayersComeOutRight() throws Exception {
    Path db = dir.resolve("cblol.duckdb");
    transform(FIXTURE, db);

    assertThat(
            query(
                db,
                "SELECT p.nickname, s.role, s.champion, t.name FROM player_game_stats s"
                    + " JOIN players p ON p.id = s.player_id JOIN teams t ON t.id = s.team_id"
                    + " WHERE s.first_blood_kill"))
        .containsExactly(List.of("TitaN", "adc", "Corki", "paiN Gaming"));
    assertThat(
            query(
                db,
                "SELECT s.champion, s.side, s.win, p.real_name, p.main_role,"
                    + " len(s.items) > 0, list_contains(s.summoner_spells, 'Flash')"
                    + " FROM player_game_stats s JOIN players p ON p.id = s.player_id"
                    + " WHERE p.nickname ILIKE 'tinowns'"))
        .containsExactly(List.of("Azir", "blue", "true", "Thiago Sartori", "mid", "true", "true"));
    assertThat(query(db, "SELECT champion FROM player_game_stats WHERE role = 'top'"))
        .containsExactlyInAnyOrder(List.of("K'Sante"), List.of("Gnar"));
  }

  @Test
  void teamObjectivesUseTheTimelineForDragons() throws Exception {
    Path db = dir.resolve("cblol.duckdb");
    transform(FIXTURE, db);

    assertThat(
            query(
                db,
                "SELECT side, win, kills, deaths, dragons, elder_dragons, dragon_soul, barons,"
                    + " void_grubs, atakhans, first_blood FROM team_game_stats"
                    + " ORDER BY side"))
        .containsExactly(
            List.of("blue", "true", "19", "9", "3", "0", "null", "1", "2", "1", "false"),
            List.of("red", "false", "9", "19", "3", "0", "null", "0", "4", "0", "true"));
  }

  @Test
  void refusesToBuildWhenLeaguepediaAndRiotDisagree() throws Exception {
    Path raw = copyFixture(dir);
    Path players = raw.resolve("cargo/scoreboard_players.json");
    Files.writeString(players, Files.readString(players).replace("\"K'Sante\"", "\"Aatrox\""));

    assertThatThrownBy(() -> transform(raw, dir.resolve("cblol.duckdb")))
        .hasMessageContaining("LOLTMNT01_191597")
        .hasMessageContaining("Aatrox");
    assertThat(dir.resolve("cblol.duckdb")).doesNotExist();
  }

  @Test
  void organizationDefaultsToTheTeamNameAndCanGroupTeams() throws Exception {
    Path db = dir.resolve("cblol.duckdb");
    transform(
        FIXTURE, db, List.of(new TransformProperties.Organization("paiN Gaming", "paiN Org")));

    assertThat(query(db, "SELECT name, organization FROM teams ORDER BY name"))
        .containsExactly(List.of("LOUD", "LOUD"), List.of("paiN Gaming", "paiN Org"));
  }

  @Test
  void rejectsOrganizationMappingsForUnknownTeams() {
    assertThatThrownBy(() ->
            transform(
                FIXTURE,
                dir.resolve("cblol.duckdb"),
                List.of(new TransformProperties.Organization("Isurus Estrall", "Isurus"))))
        .hasMessageContaining("isurus estrall");
  }

  @Test
  void unescapesHtmlFromInfoboxes() {
    assertThat(Transformer.unescapeHtml("Gabriel&nbsp;Agust&amp;n")).isEqualTo("Gabriel Agust&n");
  }

  static Transformer.Report transform(Path raw, Path db) {
    return transform(raw, db, List.of());
  }

  static Transformer.Report transform(
      Path raw, Path db, List<TransformProperties.Organization> organizations) {
    return new Transformer(
            new ObjectMapper(), new TransformProperties(raw, db, "LTA South", organizations))
        .run();
  }

  static List<List<String>> query(Path db, String sql) throws Exception {
    try (Connection connection = DriverManager.getConnection("jdbc:duckdb:" + db);
        Statement statement = connection.createStatement();
        ResultSet rs = statement.executeQuery(sql)) {
      List<List<String>> rows = new ArrayList<>();
      int columns = rs.getMetaData().getColumnCount();
      while (rs.next()) {
        List<String> row = new ArrayList<>();
        for (int i = 1; i <= columns; i++) {
          row.add(String.valueOf(rs.getString(i)));
        }
        rows.add(row);
      }
      return rows;
    }
  }

  static Path copyFixture(Path dir) throws IOException {
    Path target = dir.resolve("raw");
    try (Stream<Path> files = Files.walk(FIXTURE)) {
      for (Path source : files.toList()) {
        Path copy = target.resolve(FIXTURE.relativize(source).toString());
        if (Files.isDirectory(source)) {
          Files.createDirectories(copy);
        } else {
          Files.copy(source, copy);
        }
      }
    }
    return target;
  }
}
