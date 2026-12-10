package com.cblolz.transform;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.cblolz.TestDatabase;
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
    Path db = dir.resolve("cblolz.duckdb");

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
    Path db = dir.resolve("cblolz.duckdb");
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
    Path db = dir.resolve("cblolz.duckdb");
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

    assertThatThrownBy(() -> transform(raw, dir.resolve("cblolz.duckdb")))
        .hasMessageContaining("LOLTMNT01_191597")
        .hasMessageContaining("Aatrox");
    assertThat(dir.resolve("cblolz.duckdb")).doesNotExist();
  }

  @Test
  void organizationDefaultsToTheTeamNameAndCanGroupTeams() throws Exception {
    Path db = dir.resolve("cblolz.duckdb");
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
                dir.resolve("cblolz.duckdb"),
                List.of(new TransformProperties.Organization("Isurus Estrall", "Isurus"))))
        .hasMessageContaining("isurus estrall");
  }

  @Test
  void aTabListedInStagesMakesTheGameAPlayoffsGame() throws Exception {
    Path db = dir.resolve("cblolz.duckdb");
    transform(FIXTURE, db, List.of(), split1("Round 1"));

    assertThat(query(db, "SELECT playoffs, round_name FROM games"))
        .containsExactly(List.of("true", "Round 1"));
  }

  @Test
  void weekTabsNeedNoStages() throws Exception {
    Path raw = fixtureWith("cargo/match_schedule.json", "\"Round 1\"", "\"Week 2\"");
    Path db = dir.resolve("cblolz.duckdb");
    transform(raw, db, List.of(), List.of());

    assertThat(query(db, "SELECT playoffs, round_name FROM games"))
        .containsExactly(List.of("false", "Week 2"));
  }

  @Test
  void aPlayoffsPageMakesEveryGameAPlayoffsGame() throws Exception {
    Path raw =
        fixtureWith("cargo/tournaments.json", "\"IsPlayoffs\": \"0\"", "\"IsPlayoffs\": \"1\"");
    Path db = dir.resolve("cblolz.duckdb");
    transform(raw, db, List.of(), List.of());

    assertThat(query(db, "SELECT playoffs FROM games")).containsExactly(List.of("true"));
  }

  @Test
  void refusesUnlistedPagesWithTabsThatAreNotWeeks() {
    assertThatThrownBy(() -> transform(FIXTURE, dir.resolve("cblolz.duckdb"), List.of(), List.of()))
        .hasMessageContaining("'Round 1'")
        .hasMessageContaining("transform.stages");
    assertThat(dir.resolve("cblolz.duckdb")).doesNotExist();
  }

  @Test
  void refusesGamesWithoutATabOnPagesThatAreNotPlayoffs() throws Exception {
    Path raw = fixtureWith("cargo/match_schedule.json", "\"Round 1\"", "\"\"");

    assertThatThrownBy(() -> transform(raw, dir.resolve("cblolz.duckdb")))
        .hasMessageContaining("No MatchSchedule tab");
  }

  @Test
  void refusesStagesForPlayoffsPages() throws Exception {
    Path raw =
        fixtureWith("cargo/tournaments.json", "\"IsPlayoffs\": \"0\"", "\"IsPlayoffs\": \"1\"");

    assertThatThrownBy(() -> transform(raw, dir.resolve("cblolz.duckdb")))
        .hasMessageContaining("playoffs page");
  }

  @Test
  void refusesStagesThatNameUnknownTabsOrPages() {
    assertThatThrownBy(
            () -> transform(FIXTURE, dir.resolve("cblolz.duckdb"), List.of(), split1("Round 9")))
        .hasMessageContaining("Split 1 / round 9");
    List<TransformProperties.Stages> unknownPage =
        List.of(
            TestDatabase.FIXTURE_STAGES.getFirst(),
            new TransformProperties.Stages("LTA South/2025 Season/Split 7", List.of()));
    assertThatThrownBy(
            () -> transform(FIXTURE, dir.resolve("cblolz.duckdb"), List.of(), unknownPage))
        .hasMessageContaining("Split 7");
    List<TransformProperties.Stages> twice =
        List.of(unknownPage.getFirst(), unknownPage.getFirst());
    assertThatThrownBy(() -> transform(FIXTURE, dir.resolve("cblolz.duckdb"), List.of(), twice))
        .hasMessageContaining("twice");
  }

  @Test
  void buildsNextToTheTempDirectoryThatDuckDbLeavesBehind() throws Exception {
    Path db = dir.resolve("cblolz.duckdb");
    Path duckDbTemp = Files.createDirectories(dir.resolve("cblolz.duckdb.tmp"));
    Files.createFile(duckDbTemp.resolve("duckdb_temp_1_0_owner"));

    transform(FIXTURE, db);

    assertThat(query(db, "SELECT count(*) FROM games")).containsExactly(List.of("1"));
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
    return transform(raw, db, organizations, TestDatabase.FIXTURE_STAGES);
  }

  static Transformer.Report transform(
      Path raw,
      Path db,
      List<TransformProperties.Organization> organizations,
      List<TransformProperties.Stages> stages) {
    return new Transformer(
            new ObjectMapper(),
            new TransformProperties(raw, db, "LTA South", organizations, stages))
        .run();
  }

  private static List<TransformProperties.Stages> split1(String... playoffTabs) {
    return List.of(
        new TransformProperties.Stages("LTA South/2025 Season/Split 1", List.of(playoffTabs)));
  }

  private Path fixtureWith(String file, String from, String to) throws IOException {
    Path raw = copyFixture(dir);
    Path path = raw.resolve(file);
    String text = Files.readString(path);
    assertThat(text).contains(from);
    Files.writeString(path, text.replace(from, to));
    return raw;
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
