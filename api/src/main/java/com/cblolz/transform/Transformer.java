package com.cblolz.transform;

import static java.nio.file.StandardCopyOption.ATOMIC_MOVE;
import static java.nio.file.StandardCopyOption.REPLACE_EXISTING;

import com.cblolz.RawFiles;
import com.cblolz.transform.Tables.Champions;
import com.cblolz.transform.Tables.GameEvents;
import com.cblolz.transform.Tables.Games;
import com.cblolz.transform.Tables.ItemPurchases;
import com.cblolz.transform.Tables.Items;
import com.cblolz.transform.Tables.PicksBans;
import com.cblolz.transform.Tables.PlayerFrames;
import com.cblolz.transform.Tables.PlayerGameStats;
import com.cblolz.transform.Tables.Players;
import com.cblolz.transform.Tables.TeamGameStats;
import com.cblolz.transform.Tables.Teams;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.time.LocalDate;
import java.time.LocalDateTime;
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
    private final Map<Integer, Row> champions = new TreeMap<>();
    private final Map<Integer, Row> items = new TreeMap<>();
    private final Map<Integer, String> runes = new HashMap<>();
    private final Map<String, Integer> teamIds = new HashMap<>();
    private final List<Row> teams = new ArrayList<>();
    private final Map<String, Integer> playerIdByLink = new HashMap<>();
    private final List<Row> players = new ArrayList<>();
    private final List<Row> games = new ArrayList<>();
    private final List<Row> teamStats = new ArrayList<>();
    private final List<Row> playerStats = new ArrayList<>();
    private final List<Row> picksBans = new ArrayList<>();
    private final List<Row> gameEvents = new ArrayList<>();
    private final List<Row> playerFrames = new ArrayList<>();
    private final List<Row> itemPurchases = new ArrayList<>();
    private final Map<String, Integer> championIdByLetters = new HashMap<>();
    private final PlayoffStages stages = new PlayoffStages(properties.stages());

    void writeTo(DuckDbWriter db) {
      loadDataDragon();
      loadTeams();
      loadPlayers();
      loadGames();
      db.insert(Teams.TABLE, teams);
      db.insert(Players.TABLE, players);
      db.insert(Champions.TABLE, champions.values());
      db.insert(Items.TABLE, items.values());
      db.insert(Games.TABLE, games);
      db.insert(TeamGameStats.TABLE, teamStats);
      db.insert(PlayerGameStats.TABLE, playerStats);
      db.insert(PicksBans.TABLE, picksBans);
      db.insert(GameEvents.TABLE, gameEvents);
      db.insert(PlayerFrames.TABLE, playerFrames);
      db.insert(ItemPurchases.TABLE, itemPurchases);
    }

    private void loadDataDragon() {
      List<String> versions = raw.ddragonVersions();
      String latest = versions.get(versions.size() - 1);
      JsonNode titles = raw.ddragon(latest, "pt_BR", "champion.json").path("data");
      for (JsonNode champion : raw.ddragon(latest, "en_US", "champion.json").path("data")) {
        Row row = Champions.TABLE.row();
        row.set(Champions.ID, Integer.parseInt(champion.path("key").asText()));
        row.set(Champions.DDRAGON_KEY, champion.path("id").asText());
        row.set(Champions.NAME, champion.path("name").asText());
        row.set(
            Champions.TITLE, titles.path(champion.path("id").asText()).path("title").asText(null));
        List<String> tags = new ArrayList<>();
        champion.path("tags").forEach(tag -> tags.add(tag.asText()));
        row.set(Champions.CLASSES, tags);
        champions.put(row.get(Champions.ID), row);
        championIdByLetters.put(letters(row.get(Champions.NAME)), row.get(Champions.ID));
      }
      // Oldest to newest, so each item keeps its most recent name and price.
      for (String version : versions) {
        JsonNode portuguese = raw.ddragon(version, "pt_BR", "item.json").path("data");
        raw.ddragon(version, "en_US", "item.json")
            .path("data")
            .properties()
            .forEach(entry -> {
              Row row = Items.TABLE.row();
              row.set(Items.ID, Integer.parseInt(entry.getKey()));
              row.set(
                  Items.NAME_PT,
                  portuguese
                      .path(entry.getKey())
                      .path("name")
                      .asText(entry.getValue().path("name").asText()));
              row.set(Items.NAME_EN, entry.getValue().path("name").asText());
              row.set(Items.TOTAL_COST, entry.getValue().path("gold").path("total").asInt());
              items.put(row.get(Items.ID), row);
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
        Row team = Teams.TABLE.row();
        team.set(Teams.ID, id);
        team.set(Teams.NAME, row.get("Name"));
        team.set(Teams.SHORT_NAME, blankToNull(row.get("Short")));
        team.set(Teams.COUNTRY, blankToNull(row.get("Location")));
        String organization = organizations.remove(lower(row.get("Name")));
        team.set(Teams.ORGANIZATION, organization != null ? organization : row.get("Name"));
        team.set(Teams.LEAGUEPEDIA_PAGE, row.get("OverviewPage"));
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
        Row player = Players.TABLE.row();
        player.set(Players.ID, id);
        player.set(
            Players.NICKNAME, info != null && !info.get("ID").isBlank() ? info.get("ID") : page);
        player.set(
            Players.REAL_NAME, info == null ? null : blankToNull(unescapeHtml(info.get("Name"))));
        player.set(Players.COUNTRY, info == null ? null : blankToNull(info.get("Country")));
        String birth = info == null ? null : blankToNull(info.get("Birthdate"));
        player.set(Players.BIRTH_DATE, birth == null ? null : LocalDate.parse(birth));
        player.set(
            Players.MAIN_ROLE,
            rolesByPage.get(page).entrySet().stream()
                .max(
                    Map.Entry.<String, Long>comparingByValue()
                        .thenComparing(Map.Entry.comparingByKey()))
                .orElseThrow()
                .getKey());
        player.set(Players.LEAGUEPEDIA_PAGE, page);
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
        String id = RawFiles.gameId(metadata.get("StatsPage"));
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

      Row row = Games.TABLE.row();
      row.set(Games.ID, id);
      row.set(Games.SERIES_ID, game.get("MatchId"));
      row.set(Games.GAME_IN_SERIES, Integer.parseInt(game.get("NGameInMatch")));
      row.set(Games.BEST_OF, serie == null ? null : parseIntOrNull(serie.get("BestOf")));
      row.set(Games.LEAGUE, properties.league());
      row.set(Games.TOURNAMENT, tournament.get("Name"));
      row.set(Games.YEAR, Integer.parseInt(tournament.get("Year")));
      row.set(Games.SPLIT, Integer.parseInt(tournament.get("SplitNumber")));
      String tab = serie == null ? null : blankToNull(serie.get("Tab"));
      row.set(Games.PLAYOFFS, stages.isPlayoffs(tournament, tab));
      row.set(Games.ROUND_NAME, tab);
      row.set(Games.START_TIME_UTC, utcTime(game.get("DateTimeUTC")));
      row.set(Games.PATCH, blankToNull(game.get("Patch")));
      row.set(Games.GAME_VERSION, riot.path("gameVersion").asText(null));
      row.set(Games.DURATION_SECONDS, requiredInt(riot, "gameDuration"));
      row.set(Games.BLUE_TEAM_ID, blue);
      row.set(Games.RED_TEAM_ID, red);
      row.set(Games.WINNER_TEAM_ID, blueWon ? blue : red);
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
        Row stats =
            playerRow(
                id,
                player,
                participants.path(index),
                side == 1 ? blue : red,
                side == 1 ? red : blue);
        playerStats.add(stats);
        int playerId = stats.get(PlayerGameStats.PLAYER_ID);
        String role = stats.get(PlayerGameStats.ROLE);
        byParticipantId.put(
            requiredInt(participants.path(index), "participantId"),
            new TimelineRows.Participant(playerId, stats.get(PlayerGameStats.TEAM_ID), role));
        played.put(
            side + "/" + role,
            new DraftRows.Played(playerId, stats.get(PlayerGameStats.CHAMPION_ID)));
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
              championId -> champions.get(championId).get(Champions.NAME),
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

    private Row teamRow(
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
      Row row = TeamGameStats.TABLE.row();
      row.set(TeamGameStats.GAME_ID, gameId);
      row.set(TeamGameStats.TEAM_ID, team);
      row.set(TeamGameStats.OPPONENT_TEAM_ID, opponent);
      row.set(TeamGameStats.SIDE, riotTeamId == 100 ? "blue" : "red");
      row.set(TeamGameStats.WIN, riotTeam(riot, riotTeamId).path("win").asBoolean());
      row.set(TeamGameStats.KILLS, objectives.path("champion").path("kills").asInt());
      row.set(TeamGameStats.DEATHS, deaths);
      row.set(TeamGameStats.ASSISTS, assists);
      row.set(TeamGameStats.GOLD, gold);
      row.set(TeamGameStats.TOWERS, objectives.path("tower").path("kills").asInt());
      row.set(TeamGameStats.INHIBITORS, objectives.path("inhibitor").path("kills").asInt());
      row.set(TeamGameStats.DRAGONS, elemental);
      row.set(TeamGameStats.ELDER_DRAGONS, elder);
      row.set(TeamGameStats.DRAGON_SOUL, dragons.soulTeam == riotTeamId ? dragons.soulName : null);
      row.set(TeamGameStats.BARONS, objectives.path("baron").path("kills").asInt());
      row.set(TeamGameStats.RIFT_HERALDS, objectives.path("riftHerald").path("kills").asInt());
      row.set(TeamGameStats.VOID_GRUBS, objectives.path("horde").path("kills").asInt());
      // Atakhan only exists from 2025; absent means none.
      row.set(TeamGameStats.ATAKHANS, objectives.path("atakhan").path("kills").asInt(0));
      row.set(TeamGameStats.FIRST_BLOOD, objectives.path("champion").path("first").asBoolean());
      row.set(TeamGameStats.FIRST_TOWER, objectives.path("tower").path("first").asBoolean());
      row.set(TeamGameStats.FIRST_DRAGON, objectives.path("dragon").path("first").asBoolean());
      row.set(TeamGameStats.FIRST_BARON, objectives.path("baron").path("first").asBoolean());
      row.set(
          TeamGameStats.FIRST_INHIBITOR, objectives.path("inhibitor").path("first").asBoolean());
      return row;
    }

    private Row playerRow(
        String gameId, Map<String, String> player, JsonNode p, int team, int opponent) {
      int championId = requiredInt(p, "championId");
      Row champion = champions.get(championId);
      if (champion == null) {
        throw new IllegalStateException("Unknown champion id " + championId);
      }
      String championName = champion.get(Champions.NAME);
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
      Row row = PlayerGameStats.TABLE.row();
      row.set(PlayerGameStats.GAME_ID, gameId);
      row.set(PlayerGameStats.PLAYER_ID, playerIdByLink.get(player.get("Link")));
      row.set(PlayerGameStats.TEAM_ID, team);
      row.set(PlayerGameStats.OPPONENT_TEAM_ID, opponent);
      row.set(PlayerGameStats.ROLE, role(player.get("Role")));
      row.set(PlayerGameStats.SIDE, "1".equals(player.get("Side")) ? "blue" : "red");
      row.set(PlayerGameStats.WIN, p.path("win").asBoolean());
      row.set(PlayerGameStats.CHAMPION_ID, championId);
      row.set(PlayerGameStats.CHAMPION, championName);
      row.set(PlayerGameStats.KILLS, requiredInt(p, "kills"));
      row.set(PlayerGameStats.DEATHS, requiredInt(p, "deaths"));
      row.set(PlayerGameStats.ASSISTS, requiredInt(p, "assists"));
      row.set(PlayerGameStats.GOLD, requiredInt(p, "goldEarned"));
      row.set(PlayerGameStats.GOLD_SPENT, requiredInt(p, "goldSpent"));
      row.set(
          PlayerGameStats.CS,
          requiredInt(p, "totalMinionsKilled") + requiredInt(p, "neutralMinionsKilled"));
      row.set(PlayerGameStats.JUNGLE_CS, requiredInt(p, "neutralMinionsKilled"));
      row.set(PlayerGameStats.CHAMPION_LEVEL, requiredInt(p, "champLevel"));
      row.set(PlayerGameStats.DAMAGE_TO_CHAMPIONS, requiredInt(p, "totalDamageDealtToChampions"));
      row.set(
          PlayerGameStats.PHYSICAL_DAMAGE_TO_CHAMPIONS,
          requiredInt(p, "physicalDamageDealtToChampions"));
      row.set(
          PlayerGameStats.MAGIC_DAMAGE_TO_CHAMPIONS, requiredInt(p, "magicDamageDealtToChampions"));
      row.set(
          PlayerGameStats.TRUE_DAMAGE_TO_CHAMPIONS, requiredInt(p, "trueDamageDealtToChampions"));
      row.set(PlayerGameStats.TOTAL_DAMAGE, requiredInt(p, "totalDamageDealt"));
      row.set(PlayerGameStats.DAMAGE_TAKEN, requiredInt(p, "totalDamageTaken"));
      row.set(PlayerGameStats.DAMAGE_MITIGATED, requiredInt(p, "damageSelfMitigated"));
      row.set(PlayerGameStats.DAMAGE_TO_TOWERS, requiredInt(p, "damageDealtToTurrets"));
      row.set(PlayerGameStats.DAMAGE_TO_OBJECTIVES, requiredInt(p, "damageDealtToObjectives"));
      row.set(PlayerGameStats.HEALING, requiredInt(p, "totalHeal"));
      row.set(PlayerGameStats.ALLY_HEALING, requiredInt(p, "totalHealsOnTeammates"));
      row.set(PlayerGameStats.ALLY_SHIELDING, requiredInt(p, "totalDamageShieldedOnTeammates"));
      row.set(PlayerGameStats.CC_TIME_SECONDS, requiredInt(p, "timeCCingOthers"));
      row.set(PlayerGameStats.VISION_SCORE, requiredInt(p, "visionScore"));
      row.set(PlayerGameStats.WARDS_PLACED, requiredInt(p, "wardsPlaced"));
      row.set(PlayerGameStats.WARDS_KILLED, requiredInt(p, "wardsKilled"));
      row.set(PlayerGameStats.CONTROL_WARDS_BOUGHT, requiredInt(p, "visionWardsBoughtInGame"));
      row.set(PlayerGameStats.DOUBLE_KILLS, requiredInt(p, "doubleKills"));
      row.set(PlayerGameStats.TRIPLE_KILLS, requiredInt(p, "tripleKills"));
      row.set(PlayerGameStats.QUADRA_KILLS, requiredInt(p, "quadraKills"));
      row.set(PlayerGameStats.PENTA_KILLS, requiredInt(p, "pentaKills"));
      row.set(PlayerGameStats.LARGEST_KILLING_SPREE, requiredInt(p, "largestKillingSpree"));
      row.set(PlayerGameStats.SOLO_KILLS, optionalInt(challenges, "soloKills"));
      row.set(PlayerGameStats.FIRST_BLOOD_KILL, requiredBoolean(p, "firstBloodKill"));
      row.set(PlayerGameStats.FIRST_BLOOD_ASSIST, requiredBoolean(p, "firstBloodAssist"));
      row.set(PlayerGameStats.FIRST_TOWER_KILL, requiredBoolean(p, "firstTowerKill"));
      row.set(PlayerGameStats.FIRST_TOWER_ASSIST, requiredBoolean(p, "firstTowerAssist"));
      row.set(PlayerGameStats.TURRET_KILLS, requiredInt(p, "turretKills"));
      row.set(PlayerGameStats.TURRET_PLATES, optionalInt(challenges, "turretPlatesTaken"));
      row.set(PlayerGameStats.OBJECTIVES_STOLEN, requiredInt(p, "objectivesStolen"));
      row.set(
          PlayerGameStats.KILL_PARTICIPATION,
          challenges.path("killParticipation").isNumber()
              ? challenges.path("killParticipation").asDouble()
              : null);
      row.set(
          PlayerGameStats.MAX_CS_ADVANTAGE,
          optionalInt(challenges, "maxCsAdvantageOnLaneOpponent"));
      row.set(PlayerGameStats.TIME_DEAD_SECONDS, requiredInt(p, "totalTimeSpentDead"));
      row.set(PlayerGameStats.ITEMS, inventory);
      int trinket = requiredInt(p, "item6");
      row.set(PlayerGameStats.TRINKET, trinket == 0 ? null : trinket);
      row.set(
          PlayerGameStats.KEYSTONE,
          runes.get(styles.path(0).path("selections").path(0).path("perk").asInt()));
      row.set(PlayerGameStats.PRIMARY_RUNE_TREE, runes.get(styles.path(0).path("style").asInt()));
      row.set(PlayerGameStats.SECONDARY_RUNE_TREE, runes.get(styles.path(1).path("style").asInt()));
      String spells = blankToNull(player.get("SummonerSpells"));
      row.set(
          PlayerGameStats.SUMMONER_SPELLS,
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

  /** Leaguepedia times look like "2025-01-25 17:00:00" (UTC). */
  static LocalDateTime utcTime(String text) {
    return LocalDateTime.parse(text.strip().replace(' ', 'T'));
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
