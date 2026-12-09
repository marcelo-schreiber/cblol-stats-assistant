package com.cblolz.transform;

import static java.nio.file.StandardCopyOption.ATOMIC_MOVE;
import static java.nio.file.StandardCopyOption.REPLACE_EXISTING;

import com.cblolz.ingest.RawIngestor;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Builds {@code cblolz.duckdb} from a raw snapshot. Deterministic: the same snapshot always gives
 * the same database. Every game is cross-checked between Leaguepedia and the Riot JSON (champion
 * per role, winner, draft) and between the Riot timeline and the match totals (see {@link
 * TimelineRows}); a mismatch stops the build instead of producing wrong rows.
 */
public final class Transformer {

  private static final Logger log = LoggerFactory.getLogger(Transformer.class);

  private static final Map<String, String> ROLES =
      Map.of("Top", "top", "Jungle", "jungle", "Mid", "mid", "Bot", "adc", "Support", "support");

  private final RawSnapshot raw;
  private final TransformProperties properties;

  public Transformer(ObjectMapper json, TransformProperties properties) {
    this.raw = new RawSnapshot(properties.rawDir(), json);
    this.properties = properties;
  }

  public record Report(Map<String, Long> rowCounts, int warnings) {}

  public Report run() {
    Path output = properties.output().toAbsolutePath();
    // Not "<output>.tmp": that is DuckDB's own temp directory, created next to the database
    // whenever the app queries it.
    Path tmp = output.resolveSibling(output.getFileName() + ".building");
    try {
      Files.createDirectories(output.getParent());
      Files.deleteIfExists(tmp);
      Files.deleteIfExists(tmp.resolveSibling(tmp.getFileName() + ".wal"));
      Build build = new Build();
      Map<String, Long> counts;
      try (DuckDbWriter db = new DuckDbWriter(tmp.toString())) {
        db.runScript("/db/schema.sql");
        build.writeTo(db);
        counts = db.rowCounts();
        db.checkpoint();
      }
      Files.move(tmp, output, REPLACE_EXISTING, ATOMIC_MOVE);
      log.info("Wrote {} with {} ({} warnings)", output, counts, build.warnings);
      return new Report(counts, build.warnings);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    } catch (SQLException e) {
      throw new IllegalStateException("DuckDB failed: " + e.getMessage(), e);
    }
  }

  /** One build: lookups from the raw snapshot, then rows per table. */
  private final class Build {

    private int warnings;
    private final Map<Integer, Map<String, Object>> champions = new TreeMap<>();
    private final Map<Integer, Map<String, Object>> items = new TreeMap<>();
    private final Map<Integer, String> runes = new HashMap<>();
    private final Map<String, Integer> teamIds = new HashMap<>();
    private final List<Map<String, Object>> teams = new ArrayList<>();
    private final Map<String, Integer> playerIdByLink = new HashMap<>();
    private final List<Map<String, Object>> players = new ArrayList<>();
    private final List<Map<String, Object>> games = new ArrayList<>();
    private final List<Map<String, Object>> teamStats = new ArrayList<>();
    private final List<Map<String, Object>> playerStats = new ArrayList<>();
    private final List<Map<String, Object>> picksBans = new ArrayList<>();
    private final List<Map<String, Object>> gameEvents = new ArrayList<>();
    private final List<Map<String, Object>> playerFrames = new ArrayList<>();
    private final List<Map<String, Object>> itemPurchases = new ArrayList<>();
    private final Map<String, Integer> championIdByLetters = new HashMap<>();
    private final PlayoffStages stages = new PlayoffStages(properties.stages());

    void writeTo(DuckDbWriter db) {
      loadDataDragon();
      loadTeams();
      loadPlayers();
      loadGames();
      db.insert("teams", teams);
      db.insert("players", players);
      db.insert("champions", champions.values());
      db.insert("items", items.values());
      db.insert("games", games);
      db.insert("team_game_stats", teamStats);
      db.insert("player_game_stats", playerStats);
      db.insert("picks_bans", picksBans);
      db.insert("game_events", gameEvents);
      db.insert("player_frames", playerFrames);
      db.insert("item_purchases", itemPurchases);
    }

    private void loadDataDragon() {
      List<String> versions = raw.ddragonVersions();
      String latest = versions.get(versions.size() - 1);
      JsonNode titles = raw.ddragon(latest, "pt_BR", "champion.json").path("data");
      for (JsonNode champion : raw.ddragon(latest, "en_US", "champion.json").path("data")) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("id", Integer.parseInt(champion.path("key").asText()));
        row.put("ddragon_key", champion.path("id").asText());
        row.put("name", champion.path("name").asText());
        row.put("title", titles.path(champion.path("id").asText()).path("title").asText(null));
        List<String> tags = new ArrayList<>();
        champion.path("tags").forEach(tag -> tags.add(tag.asText()));
        row.put("classes", tags);
        champions.put((Integer) row.get("id"), row);
        championIdByLetters.put(letters((String) row.get("name")), (Integer) row.get("id"));
      }
      // Oldest to newest, so each item keeps its most recent name and price.
      for (String version : versions) {
        JsonNode portuguese = raw.ddragon(version, "pt_BR", "item.json").path("data");
        raw.ddragon(version, "en_US", "item.json")
            .path("data")
            .properties()
            .forEach(entry -> {
              Map<String, Object> row = new LinkedHashMap<>();
              row.put("id", Integer.parseInt(entry.getKey()));
              row.put(
                  "name_pt",
                  portuguese
                      .path(entry.getKey())
                      .path("name")
                      .asText(entry.getValue().path("name").asText()));
              row.put("name_en", entry.getValue().path("name").asText());
              row.put("total_cost", entry.getValue().path("gold").path("total").asInt());
              items.put((Integer) row.get("id"), row);
            });
        for (JsonNode tree : raw.ddragon(version, "en_US", "runesReforged.json")) {
          runes.put(tree.path("id").asInt(), tree.path("name").asText());
          for (JsonNode slot : tree.path("slots")) {
            for (JsonNode rune : slot.path("runes")) {
              runes.put(rune.path("id").asInt(), rune.path("name").asText());
            }
          }
        }
      }
    }

    private void loadTeams() {
      Map<String, String> organizations = new HashMap<>();
      for (TransformProperties.Organization mapping : properties.organizations()) {
        organizations.put(lower(mapping.team()), mapping.organization());
      }
      List<Map<String, String>> rows = new ArrayList<>(raw.cargo("teams"));
      rows.sort(Comparator.comparing(row -> row.get("Name").toLowerCase(Locale.ROOT)));
      int id = 1;
      for (Map<String, String> row : rows) {
        Map<String, Object> team = new LinkedHashMap<>();
        team.put("id", id);
        team.put("name", row.get("Name"));
        team.put("short_name", blankToNull(row.get("Short")));
        team.put("country", blankToNull(row.get("Location")));
        String organization = organizations.remove(lower(row.get("Name")));
        team.put("organization", organization != null ? organization : row.get("Name"));
        team.put("leaguepedia_page", row.get("OverviewPage"));
        teams.add(team);
        teamIds.put(lower(row.get("OverviewPage")), id);
        teamIds.putIfAbsent(lower(row.get("Name")), id);
        id++;
      }
      if (!organizations.isEmpty()) {
        throw new IllegalStateException(
            "transform.organizations names teams that are not in the data: "
                + organizations.keySet());
      }
    }

    private int teamId(String name, String context) {
      Integer id = teamIds.get(lower(name));
      if (id == null) {
        throw new IllegalStateException("Unknown team '%s' in %s".formatted(name, context));
      }
      return id;
    }

    private void loadPlayers() {
      Map<String, Map<String, String>> infoByName = new HashMap<>();
      for (Map<String, String> row : raw.cargo("players")) {
        infoByName.putIfAbsent(lower(row.get("AllName")), row);
      }
      List<Map<String, String>> scoreboard = raw.cargo("scoreboard_players");
      // A player who renamed mid-season has two Links but one page: one row per page.
      Map<String, String> pageByLink = new LinkedHashMap<>();
      Map<String, Map<String, Long>> rolesByPage = new HashMap<>();
      for (Map<String, String> row : scoreboard) {
        Map<String, String> info = infoByName.get(lower(row.get("Link")));
        String page = info != null ? info.get("OverviewPage") : row.get("Link");
        pageByLink.put(row.get("Link"), page);
        rolesByPage
            .computeIfAbsent(page, p -> new HashMap<>())
            .merge(role(row.get("Role")), 1L, (a, b) -> a + b);
      }
      Map<String, Map<String, String>> infoByPage = new HashMap<>();
      pageByLink.forEach((link, page) -> infoByPage.putIfAbsent(page, infoByName.get(lower(link))));
      List<String> pages =
          infoByPage.keySet().stream().sorted(Comparator.comparing(Transformer::lower)).toList();
      Map<String, Integer> idByPage = new HashMap<>();
      int id = 1;
      for (String page : pages) {
        Map<String, String> info = infoByPage.get(page);
        if (info == null) {
          warn("No Leaguepedia infobox for player " + page);
        }
        Map<String, Object> player = new LinkedHashMap<>();
        player.put("id", id);
        player.put("nickname", info != null && !info.get("ID").isBlank() ? info.get("ID") : page);
        player.put("real_name", info == null ? null : blankToNull(unescapeHtml(info.get("Name"))));
        player.put("country", info == null ? null : blankToNull(info.get("Country")));
        String birth = info == null ? null : blankToNull(info.get("Birthdate"));
        player.put("birth_date", birth == null ? null : LocalDate.parse(birth));
        player.put(
            "main_role",
            rolesByPage.get(page).entrySet().stream()
                .max(
                    Map.Entry.<String, Long>comparingByValue()
                        .thenComparing(Map.Entry.comparingByKey()))
                .orElseThrow()
                .getKey());
        player.put("leaguepedia_page", page);
        players.add(player);
        idByPage.put(page, id++);
      }
      pageByLink.forEach((link, page) -> playerIdByLink.put(link, idByPage.get(page)));
    }

    private void loadGames() {
      Map<String, Map<String, String>> tournaments =
          index(raw.cargo("tournaments"), "OverviewPage");
      Map<String, Map<String, String>> series = index(raw.cargo("match_schedule"), "MatchId");
      Map<String, Map<String, String>> postgame = index(raw.cargo("postgame_metadata"), "GameId");
      Map<String, Map<String, String>> drafts = index(raw.cargo("picks_and_bans"), "GameId");
      Map<String, List<Map<String, String>>> scoreboard =
          raw.cargo("scoreboard_players").stream()
              .collect(Collectors.groupingBy(row -> row.get("GameId")));
      List<Map<String, String>> sorted = new ArrayList<>(raw.cargo("scoreboard_games"));
      sorted.sort(Comparator.comparing(row -> row.get("GameId")));
      for (Map<String, String> game : sorted) {
        String gameId = game.get("GameId");
        Map<String, String> metadata = required(postgame, gameId, "postgame metadata");
        String id = RawIngestor.fileId(metadata.get("StatsPage"));
        try {
          addGame(
              id,
              game,
              required(tournaments, game.get("OverviewPage"), "tournament"),
              series.get(game.get("MatchId")),
              required(scoreboard, gameId, "scoreboard players"),
              required(drafts, gameId, "picks and bans"),
              raw.game(id),
              raw.timeline(id));
        } catch (RuntimeException e) {
          throw new IllegalStateException("Game " + id + " (" + gameId + "): " + e.getMessage(), e);
        }
      }
      stages.checkAllUsed();
    }

    private void addGame(
        String id,
        Map<String, String> game,
        Map<String, String> tournament,
        Map<String, String> serie,
        List<Map<String, String>> scoreboard,
        Map<String, String> draft,
        JsonNode riot,
        JsonNode timeline) {
      int blue = teamId(game.get("Team1"), "Team1");
      int red = teamId(game.get("Team2"), "Team2");
      boolean blueWon = "1".equals(game.get("Winner"));
      JsonNode riotBlue = riotTeam(riot, 100);
      if (riotBlue.path("win").asBoolean() != blueWon) {
        throw new IllegalStateException("Leaguepedia and Riot disagree on the winner");
      }

      Map<String, Object> row = new LinkedHashMap<>();
      row.put("id", id);
      row.put("series_id", game.get("MatchId"));
      row.put("game_in_series", Integer.parseInt(game.get("NGameInMatch")));
      row.put("best_of", serie == null ? null : parseIntOrNull(serie.get("BestOf")));
      row.put("league", properties.league());
      row.put("tournament", tournament.get("Name"));
      row.put("year", Integer.parseInt(tournament.get("Year")));
      row.put("split", Integer.parseInt(tournament.get("SplitNumber")));
      String tab = serie == null ? null : blankToNull(serie.get("Tab"));
      row.put("playoffs", stages.isPlayoffs(tournament, tab));
      row.put("round_name", tab);
      row.put("start_time_utc", game.get("DateTimeUTC"));
      row.put("patch", blankToNull(game.get("Patch")));
      row.put("game_version", riot.path("gameVersion").asText(null));
      row.put("duration_seconds", requiredInt(riot, "gameDuration"));
      row.put("blue_team_id", blue);
      row.put("red_team_id", red);
      row.put("winner_team_id", blueWon ? blue : red);
      games.add(row);

      Dragons dragons = Dragons.from(timeline);
      teamStats.add(teamRow(id, riot, 100, blue, red, dragons));
      teamStats.add(teamRow(id, riot, 200, red, blue, dragons));

      JsonNode participants = riot.path("participants");
      Map<Integer, TimelineRows.Participant> byParticipantId = new TreeMap<>();
      Map<String, DraftRows.Played> played = new HashMap<>();
      for (Map<String, String> player : scoreboard) {
        int side = Integer.parseInt(player.get("Side"));
        int index = (side - 1) * 5 + Integer.parseInt(player.get("RoleNumber")) - 1;
        Map<String, Object> stats =
            playerRow(
                id,
                player,
                participants.path(index),
                side == 1 ? blue : red,
                side == 1 ? red : blue);
        playerStats.add(stats);
        int playerId = (Integer) stats.get("player_id");
        String role = (String) stats.get("role");
        byParticipantId.put(
            requiredInt(participants.path(index), "participantId"),
            new TimelineRows.Participant(playerId, (Integer) stats.get("team_id"), role));
        played.put(
            side + "/" + role, new DraftRows.Played(playerId, (Integer) stats.get("champion_id")));
      }
      if (byParticipantId.size() != 10) {
        throw new IllegalStateException(
            "Expected 10 participants, the scoreboard gives " + byParticipantId.size());
      }

      picksBans.addAll(
          DraftRows.rows(
              id,
              draft,
              List.of(game.get("Team1"), game.get("Team2")),
              List.of(blue, red),
              this::championIdByName,
              championId -> (String) champions.get(championId).get("name"),
              played));

      TimelineRows rows =
          new TimelineRows(id, byParticipantId, Map.of(100, blue, 200, red)).read(timeline, riot);
      if (rows.unmatchedUndos > 0) {
        warn("Game %s: %d purchase undos without a purchase".formatted(id, rows.unmatchedUndos));
      }
      gameEvents.addAll(rows.events);
      playerFrames.addAll(rows.frames);
      itemPurchases.addAll(rows.purchases);
    }

    private Integer championIdByName(String name) {
      Integer championId = championIdByLetters.get(letters(name));
      if (championId == null) {
        throw new IllegalStateException("Unknown champion " + name);
      }
      return championId;
    }

    private Map<String, Object> teamRow(
        String gameId, JsonNode riot, int riotTeamId, int team, int opponent, Dragons dragons) {
      JsonNode objectives = riotTeam(riot, riotTeamId).path("objectives");
      int deaths = 0;
      int assists = 0;
      int gold = 0;
      for (JsonNode participant : riot.path("participants")) {
        if (participant.path("teamId").asInt() == riotTeamId) {
          deaths += requiredInt(participant, "deaths");
          assists += requiredInt(participant, "assists");
          gold += requiredInt(participant, "goldEarned");
        }
      }
      int elemental = dragons.elemental.getOrDefault(riotTeamId, 0);
      int elder = dragons.elder.getOrDefault(riotTeamId, 0);
      if (elemental + elder != objectives.path("dragon").path("kills").asInt()) {
        warn(
            "Game %s team %d: timeline has %d dragons, Riot objectives say %d"
                .formatted(
                    gameId,
                    riotTeamId,
                    elemental + elder,
                    objectives.path("dragon").path("kills").asInt()));
      }
      Map<String, Object> row = new LinkedHashMap<>();
      row.put("game_id", gameId);
      row.put("team_id", team);
      row.put("opponent_team_id", opponent);
      row.put("side", riotTeamId == 100 ? "blue" : "red");
      row.put("win", riotTeam(riot, riotTeamId).path("win").asBoolean());
      row.put("kills", objectives.path("champion").path("kills").asInt());
      row.put("deaths", deaths);
      row.put("assists", assists);
      row.put("gold", gold);
      row.put("towers", objectives.path("tower").path("kills").asInt());
      row.put("inhibitors", objectives.path("inhibitor").path("kills").asInt());
      row.put("dragons", elemental);
      row.put("elder_dragons", elder);
      row.put("dragon_soul", dragons.soulTeam == riotTeamId ? dragons.soulName : null);
      row.put("barons", objectives.path("baron").path("kills").asInt());
      row.put("rift_heralds", objectives.path("riftHerald").path("kills").asInt());
      row.put("void_grubs", objectives.path("horde").path("kills").asInt());
      // Atakhan only exists from 2025; absent means none.
      row.put("atakhans", objectives.path("atakhan").path("kills").asInt(0));
      row.put("first_blood", objectives.path("champion").path("first").asBoolean());
      row.put("first_tower", objectives.path("tower").path("first").asBoolean());
      row.put("first_dragon", objectives.path("dragon").path("first").asBoolean());
      row.put("first_baron", objectives.path("baron").path("first").asBoolean());
      row.put("first_inhibitor", objectives.path("inhibitor").path("first").asBoolean());
      return row;
    }

    private Map<String, Object> playerRow(
        String gameId, Map<String, String> player, JsonNode p, int team, int opponent) {
      int championId = requiredInt(p, "championId");
      Map<String, Object> champion = champions.get(championId);
      if (champion == null) {
        throw new IllegalStateException("Unknown champion id " + championId);
      }
      String championName = (String) champion.get("name");
      if (!letters(championName).equals(letters(player.get("Champion")))) {
        throw new IllegalStateException(
            "Riot has %s where Leaguepedia has %s for %s (%s)"
                .formatted(
                    championName, player.get("Champion"), player.get("Link"), player.get("Role")));
      }
      JsonNode challenges = p.path("challenges");
      JsonNode styles = p.path("perks").path("styles");
      List<Integer> inventory = new ArrayList<>();
      for (int slot = 0; slot <= 5; slot++) {
        int item = requiredInt(p, "item" + slot);
        if (item != 0) {
          inventory.add(item);
        }
      }
      Map<String, Object> row = new LinkedHashMap<>();
      row.put("game_id", gameId);
      row.put("player_id", playerIdByLink.get(player.get("Link")));
      row.put("team_id", team);
      row.put("opponent_team_id", opponent);
      row.put("role", role(player.get("Role")));
      row.put("side", "1".equals(player.get("Side")) ? "blue" : "red");
      row.put("win", p.path("win").asBoolean());
      row.put("champion_id", championId);
      row.put("champion", championName);
      row.put("kills", requiredInt(p, "kills"));
      row.put("deaths", requiredInt(p, "deaths"));
      row.put("assists", requiredInt(p, "assists"));
      row.put("gold", requiredInt(p, "goldEarned"));
      row.put("gold_spent", requiredInt(p, "goldSpent"));
      row.put("cs", requiredInt(p, "totalMinionsKilled") + requiredInt(p, "neutralMinionsKilled"));
      row.put("jungle_cs", requiredInt(p, "neutralMinionsKilled"));
      row.put("champion_level", requiredInt(p, "champLevel"));
      row.put("damage_to_champions", requiredInt(p, "totalDamageDealtToChampions"));
      row.put("physical_damage_to_champions", requiredInt(p, "physicalDamageDealtToChampions"));
      row.put("magic_damage_to_champions", requiredInt(p, "magicDamageDealtToChampions"));
      row.put("true_damage_to_champions", requiredInt(p, "trueDamageDealtToChampions"));
      row.put("total_damage", requiredInt(p, "totalDamageDealt"));
      row.put("damage_taken", requiredInt(p, "totalDamageTaken"));
      row.put("damage_mitigated", requiredInt(p, "damageSelfMitigated"));
      row.put("damage_to_towers", requiredInt(p, "damageDealtToTurrets"));
      row.put("damage_to_objectives", requiredInt(p, "damageDealtToObjectives"));
      row.put("healing", requiredInt(p, "totalHeal"));
      row.put("ally_healing", requiredInt(p, "totalHealsOnTeammates"));
      row.put("ally_shielding", requiredInt(p, "totalDamageShieldedOnTeammates"));
      row.put("cc_time_seconds", requiredInt(p, "timeCCingOthers"));
      row.put("vision_score", requiredInt(p, "visionScore"));
      row.put("wards_placed", requiredInt(p, "wardsPlaced"));
      row.put("wards_killed", requiredInt(p, "wardsKilled"));
      row.put("control_wards_bought", requiredInt(p, "visionWardsBoughtInGame"));
      row.put("double_kills", requiredInt(p, "doubleKills"));
      row.put("triple_kills", requiredInt(p, "tripleKills"));
      row.put("quadra_kills", requiredInt(p, "quadraKills"));
      row.put("penta_kills", requiredInt(p, "pentaKills"));
      row.put("largest_killing_spree", requiredInt(p, "largestKillingSpree"));
      row.put("solo_kills", optionalInt(challenges, "soloKills"));
      row.put("first_blood_kill", requiredBoolean(p, "firstBloodKill"));
      row.put("first_blood_assist", requiredBoolean(p, "firstBloodAssist"));
      row.put("first_tower_kill", requiredBoolean(p, "firstTowerKill"));
      row.put("first_tower_assist", requiredBoolean(p, "firstTowerAssist"));
      row.put("turret_kills", requiredInt(p, "turretKills"));
      row.put("turret_plates", optionalInt(challenges, "turretPlatesTaken"));
      row.put("objectives_stolen", requiredInt(p, "objectivesStolen"));
      row.put(
          "kill_participation",
          challenges.path("killParticipation").isNumber()
              ? challenges.path("killParticipation").asDouble()
              : null);
      row.put("max_cs_advantage", optionalInt(challenges, "maxCsAdvantageOnLaneOpponent"));
      row.put("time_dead_seconds", requiredInt(p, "totalTimeSpentDead"));
      row.put("items", inventory);
      int trinket = requiredInt(p, "item6");
      row.put("trinket", trinket == 0 ? null : trinket);
      row.put(
          "keystone", runes.get(styles.path(0).path("selections").path(0).path("perk").asInt()));
      row.put("primary_rune_tree", runes.get(styles.path(0).path("style").asInt()));
      row.put("secondary_rune_tree", runes.get(styles.path(1).path("style").asInt()));
      String spells = blankToNull(player.get("SummonerSpells"));
      row.put(
          "summoner_spells",
          spells == null
              ? null
              : Arrays.stream(spells.split(",")).map(spell -> spell.strip()).toList());
      return row;
    }

    private void warn(String message) {
      warnings++;
      log.warn(message);
    }
  }

  /** Dragon kills from the timeline, split into elemental and Elder, plus who got the soul. */
  private record Dragons(
      Map<Integer, Integer> elemental, Map<Integer, Integer> elder, int soulTeam, String soulName) {

    static Dragons from(JsonNode timeline) {
      Map<Integer, Integer> elemental = new HashMap<>();
      Map<Integer, Integer> elder = new HashMap<>();
      int soulTeam = 0;
      String soulName = null;
      for (JsonNode frame : timeline.path("frames")) {
        for (JsonNode event : frame.path("events")) {
          String type = event.path("type").asText();
          if ("DRAGON_SOUL_GIVEN".equals(type)) {
            soulName = event.path("name").asText(null);
          } else if ("ELITE_MONSTER_KILL".equals(type)
              && "DRAGON".equals(event.path("monsterType").asText())) {
            int team = event.path("killerTeamId").asInt();
            if ("ELDER_DRAGON".equals(event.path("monsterSubType").asText())) {
              elder.merge(team, 1, (a, b) -> a + b);
            } else if (elemental.merge(team, 1, (a, b) -> a + b) == 4 && soulTeam == 0) {
              // The soul goes to the first team with four elemental dragons. The soul event's
              // teamId is usually 0: it announces the soul type, not who took it.
              soulTeam = team;
            }
          }
        }
      }
      return new Dragons(elemental, elder, soulTeam, soulName);
    }
  }

  private static JsonNode riotTeam(JsonNode riot, int teamId) {
    for (JsonNode team : riot.path("teams")) {
      if (team.path("teamId").asInt() == teamId) {
        return team;
      }
    }
    throw new IllegalStateException("Riot JSON has no team " + teamId);
  }

  static String role(String leaguepediaRole) {
    String role = ROLES.get(leaguepediaRole);
    if (role == null) {
      throw new IllegalStateException("Unknown role " + leaguepediaRole);
    }
    return role;
  }

  static int requiredInt(JsonNode node, String field) {
    JsonNode value = node.path(field);
    if (!value.isNumber()) {
      throw new IllegalStateException("Missing numeric field " + field);
    }
    return value.asInt();
  }

  private static Integer optionalInt(JsonNode node, String field) {
    JsonNode value = node.path(field);
    return value.isNumber() ? value.asInt() : null;
  }

  private static boolean requiredBoolean(JsonNode node, String field) {
    JsonNode value = node.path(field);
    if (!value.isBoolean()) {
      throw new IllegalStateException("Missing boolean field " + field);
    }
    return value.asBoolean();
  }

  private static <V> V required(Map<String, V> map, String key, String what) {
    V value = map.get(key);
    if (value == null) {
      throw new IllegalStateException("Missing " + what + " for " + key);
    }
    return value;
  }

  private static Map<String, Map<String, String>> index(
      List<Map<String, String>> rows, String key) {
    return rows.stream()
        .collect(Collectors.toMap(row -> row.get(key), Function.identity(), (a, b) -> a));
  }

  private static Integer parseIntOrNull(String value) {
    return value == null || value.isBlank() ? null : Integer.valueOf(value.strip());
  }

  private static String blankToNull(String value) {
    return value == null || value.isBlank() ? null : value.strip();
  }

  private static String lower(String value) {
    return value == null ? "" : value.toLowerCase(Locale.ROOT);
  }

  /**
   * Compares champion names across sources: "K'Sante" = "KSante", "FiddleSticks" = "Fiddlesticks".
   */
  private static String letters(String value) {
    return lower(value).replaceAll("[^a-z]", "");
  }

  static String unescapeHtml(String value) {
    if (value == null) {
      return null;
    }
    return value
        .replace("&nbsp;", " ")
        .replace("&#39;", "'")
        .replace("&quot;", "\"")
        .replace("&amp;", "&");
  }
}
