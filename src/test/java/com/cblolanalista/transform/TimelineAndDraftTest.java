package com.cblolanalista.transform;

import static com.cblolanalista.transform.TransformerTest.FIXTURE;
import static com.cblolanalista.transform.TransformerTest.copyFixture;
import static com.cblolanalista.transform.TransformerTest.query;
import static com.cblolanalista.transform.TransformerTest.transform;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.function.Consumer;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * picks_bans, game_events, player_frames and item_purchases from the fixture game (LOUD blue x paiN
 * red). Expected values were read from the raw JSON, not from this code.
 */
class TimelineAndDraftTest {

  private static final String GAME = "LOLTMNT01_191597";

  @TempDir Path dir;

  @Test
  void draftFollowsTheProfessionalOrder() throws Exception {
    Path db = dir.resolve("cblol.duckdb");
    transform(FIXTURE, db);

    assertThat(
            query(
                db,
                "SELECT draft_order, action, draft_phase, side, champion, role FROM picks_bans"
                    + " ORDER BY draft_order"))
        .containsExactly(
            List.of("1", "ban", "1", "blue", "Yone", "null"),
            List.of("2", "ban", "1", "red", "Skarner", "null"),
            List.of("3", "ban", "1", "blue", "Maokai", "null"),
            List.of("4", "ban", "1", "red", "Kalista", "null"),
            List.of("5", "ban", "1", "blue", "Ambessa", "null"),
            List.of("6", "ban", "1", "red", "Varus", "null"),
            List.of("7", "pick", "1", "blue", "K'Sante", "top"),
            List.of("8", "pick", "1", "red", "Orianna", "mid"),
            List.of("9", "pick", "1", "red", "Nocturne", "jungle"),
            List.of("10", "pick", "1", "blue", "Ezreal", "adc"),
            List.of("11", "pick", "1", "blue", "Azir", "mid"),
            List.of("12", "pick", "1", "red", "Gnar", "top"),
            List.of("13", "ban", "2", "red", "Xin Zhao", "null"),
            List.of("14", "ban", "2", "blue", "Rakan", "null"),
            List.of("15", "ban", "2", "red", "Leona", "null"),
            List.of("16", "ban", "2", "blue", "Kai'Sa", "null"),
            List.of("17", "pick", "2", "red", "Corki", "adc"),
            List.of("18", "pick", "2", "blue", "Sejuani", "jungle"),
            List.of("19", "pick", "2", "blue", "Rell", "support"),
            List.of("20", "pick", "2", "red", "Alistar", "support"));
    assertThat(
            query(
                db,
                "SELECT count(*) FROM picks_bans d JOIN player_game_stats s"
                    + " ON s.game_id = d.game_id AND s.player_id = d.player_id"
                    + " AND s.champion_id = d.champion_id AND s.role = d.role"
                    + " AND s.team_id = d.team_id"))
        .containsExactly(List.of("10"));
  }

  @Test
  void aMissedBanHasNoChampion() throws Exception {
    Path raw = copyFixture(dir);
    replace(
        raw.resolve("cargo/picks_and_bans.json"),
        "\"Team2Ban5\": \"Leona\"",
        "\"Team2Ban5\": \"None\"");
    Path db = dir.resolve("cblol.duckdb");
    transform(raw, db);

    assertThat(
            query(
                db, "SELECT action, champion_id, champion FROM picks_bans WHERE draft_order = 15"))
        .containsExactly(List.of("ban", "null", "null"));
  }

  @Test
  void refusesADraftThatWasNotPlayed() throws Exception {
    Path raw = copyFixture(dir);
    replace(
        raw.resolve("cargo/picks_and_bans.json"),
        "\"Team1Pick1\": \"K'Sante\"",
        "\"Team1Pick1\": \"Aatrox\"");

    assertThatThrownBy(() -> transform(raw, dir.resolve("cblol.duckdb")))
        .hasMessageContaining(GAME)
        .hasMessageContaining("Aatrox");
  }

  @Test
  void eventsSayWhoKilledWhomWhenAndWithWhom() throws Exception {
    Path db = dir.resolve("cblol.duckdb");
    transform(FIXTURE, db);

    assertThat(
            query(
                db,
                "SELECT e.game_time_seconds, k.champion, v.champion, e.team_id = k.team_id"
                    + " FROM game_events e"
                    + " JOIN player_game_stats k ON k.game_id = e.game_id AND k.player_id = e.player_id"
                    + " JOIN player_game_stats v"
                    + " ON v.game_id = e.game_id AND v.player_id = e.victim_player_id"
                    + " WHERE e.first_blood"))
        .containsExactly(List.of("278", "Corki", "Sejuani", "true"));
    // The two ways the schema COMMENT teaches to read the assist list.
    assertThat(
            query(
                db,
                "SELECT s.champion FROM game_events e JOIN player_game_stats s"
                    + " ON s.game_id = e.game_id AND list_contains(e.assisting_player_ids, s.player_id)"
                    + " WHERE e.first_blood"))
        .containsExactlyInAnyOrder(List.of("Nocturne"), List.of("Alistar"));
    // The unnest example of the assisting_player_ids COMMENT, verbatim: it has to run and agree
    // with the assists of the match JSON.
    String example =
        "SELECT a.player_id, count(*) FROM (SELECT unnest(assisting_player_ids) AS player_id"
            + " FROM game_events WHERE event_type = 'kill') a GROUP BY a.player_id";
    assertThat(
            query(
                db,
                "SELECT comment FROM duckdb_columns() WHERE table_name = 'game_events'"
                    + " AND column_name = 'assisting_player_ids'"))
        .singleElement()
        .satisfies(row -> assertThat(row.get(0)).contains(example));
    assertThat(query(db, example + " ORDER BY 1"))
        .isEqualTo(query(db, "SELECT player_id, assists FROM player_game_stats ORDER BY 1"));
  }

  @Test
  void eventsCreditObjectivesAndStructuresToTheTeamThatTookThem() throws Exception {
    Path db = dir.resolve("cblol.duckdb");
    transform(FIXTURE, db);

    assertThat(
            query(
                db,
                "SELECT t.name, e.subtype, count(*) FROM game_events e JOIN teams t ON t.id = e.team_id"
                    + " WHERE e.event_type = 'dragon' GROUP BY ALL ORDER BY ALL"))
        .containsExactly(
            List.of("LOUD", "Infernal", "3"),
            List.of("paiN Gaming", "Cloud", "1"),
            List.of("paiN Gaming", "Infernal", "1"),
            List.of("paiN Gaming", "Mountain", "1"));
    assertThat(
            query(
                db,
                "SELECT t.name, e.event_type, count(*), count(DISTINCT e.lane) FROM game_events e"
                    + " JOIN teams t ON t.id = e.team_id"
                    + " WHERE e.event_type IN ('tower', 'inhibitor') GROUP BY ALL ORDER BY ALL"))
        .containsExactly(
            List.of("LOUD", "inhibitor", "2", "1"),
            List.of("LOUD", "tower", "8", "3"),
            List.of("paiN Gaming", "tower", "5", "3"));
    assertThat(
            query(
                db,
                "SELECT e.subtype, e.lane FROM game_events e WHERE e.event_type = 'tower'"
                    + " AND e.subtype = 'nexus'"))
        .containsExactly(List.of("nexus", "mid"), List.of("nexus", "mid"));
  }

  @Test
  void framesGiveTheGoldDifferenceAtFifteenMinutes() throws Exception {
    Path db = dir.resolve("cblol.duckdb");
    transform(FIXTURE, db);

    // The query shape the player_frames COMMENT teaches.
    assertThat(
            query(
                db,
                "SELECT s.champion, a.total_gold - b.total_gold FROM player_frames a"
                    + " JOIN player_frames b ON b.game_id = a.game_id AND b.minute = a.minute"
                    + " AND b.role = a.role AND b.team_id <> a.team_id"
                    + " JOIN player_game_stats s ON s.game_id = a.game_id AND s.player_id = a.player_id"
                    + " WHERE a.minute = 15 AND a.role = 'mid' ORDER BY 1"))
        .containsExactly(List.of("Azir", "-1699"), List.of("Orianna", "1699"));
    assertThat(
            query(
                db,
                "SELECT DISTINCT min(minute), max(minute), count(*) FROM player_frames"
                    + " GROUP BY player_id"))
        .containsExactly(List.of("0", "36", "37"));
  }

  @Test
  void theGoldDifferenceExampleInTheCommentRuns() throws Exception {
    Path db = dir.resolve("cblol.duckdb");
    transform(FIXTURE, db);
    String example =
        "SELECT a.player_id, a.total_gold - b.total_gold FROM player_frames a JOIN player_frames b"
            + " ON b.game_id = a.game_id AND b.minute = a.minute AND b.role = a.role"
            + " AND b.team_id <> a.team_id WHERE a.minute = 15";

    assertThat(query(db, "SELECT comment FROM duckdb_tables() WHERE table_name = 'player_frames'"))
        .singleElement()
        .satisfies(row -> assertThat(row.get(0)).contains(example));
    assertThat(query(db, example)).hasSize(10);
  }

  @Test
  void purchasesLeaveOutUndoneItems() throws Exception {
    Path db = dir.resolve("cblol.duckdb");
    transform(FIXTURE, db);

    // Azir bought item 2508 at 692 s, undid it, and bought it again at 809 s.
    assertThat(
            query(
                db,
                "SELECT c.game_time_seconds FROM item_purchases c JOIN player_game_stats s"
                    + " ON s.game_id = c.game_id AND s.player_id = c.player_id"
                    + " WHERE s.champion = 'Azir' AND c.item_id = 2508"))
        .containsExactly(List.of("809"));
  }

  @Test
  void anUndoWithoutAPurchaseIsAWarning() throws Exception {
    Path raw = copyFixture(dir);
    rewriteTimeline(
        raw,
        event -> {
          if ("ITEM_UNDO".equals(event.path("type").asText())
              && event.path("beforeId").asInt() == 2508) {
            ((ObjectNode) event).put("beforeId", 1);
          }
        });
    Path db = dir.resolve("cblol.duckdb");

    Transformer.Report report = transform(raw, db);

    assertThat(report.warnings()).isOne();
    assertThat(report.rowCounts()).containsEntry("item_purchases", 313L);
  }

  @Test
  void refusesATimelineThatDisagreesWithTheMatchTotals() throws Exception {
    Path raw = copyFixture(dir);
    rewriteTimeline(
        raw,
        event -> {
          if ("BARON_NASHOR".equals(event.path("monsterType").asText())) {
            ((ObjectNode) event).put("killerTeamId", 200);
          }
        });

    assertThatThrownBy(() -> transform(raw, dir.resolve("cblol.duckdb")))
        .hasMessageContaining(GAME)
        .hasMessageContaining("baron");
  }

  private static void replace(Path file, String from, String to) throws Exception {
    String text = Files.readString(file);
    assertThat(text).contains(from);
    Files.writeString(file, text.replace(from, to));
  }

  private static void rewriteTimeline(Path raw, Consumer<JsonNode> change) throws Exception {
    Path file = raw.resolve("timelines/" + GAME + ".json.gz");
    ObjectMapper json = new ObjectMapper();
    JsonNode timeline;
    try (InputStream in = new GZIPInputStream(Files.newInputStream(file))) {
      timeline = json.readTree(in);
    }
    for (JsonNode frame : timeline.path("frames")) {
      frame.path("events").forEach(change);
    }
    try (OutputStream out = new GZIPOutputStream(Files.newOutputStream(file))) {
      json.writeValue(out, timeline);
    }
  }
}
