package com.cblolanalista.transform;

import static java.nio.file.StandardCopyOption.ATOMIC_MOVE;
import static java.nio.file.StandardCopyOption.REPLACE_EXISTING;

import com.cblolanalista.ingest.RawIngestor;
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
 * Builds {@code cblol.duckdb} from a raw snapshot. Deterministic: the same snapshot always gives
 * the same database. Every game is cross-checked between Leaguepedia and the Riot JSON (champion
 * per role, winner); a mismatch stops the build instead of producing wrong rows.
 */
public final class Transformer {

  private static final Logger log = LoggerFactory.getLogger(Transformer.class);

  private static final Map<String, String> ROLES =
      Map.of("Top", "top", "Jungle", "jungle", "Mid", "mid", "Bot", "adc", "Support", "suporte");

  private final RawSnapshot raw;
  private final ObjectMapper json;
  private final TransformProperties properties;

  public Transformer(ObjectMapper json, TransformProperties properties) {
    this.raw = new RawSnapshot(properties.rawDir(), json);
    this.json = json;
    this.properties = properties;
  }

  public record Report(Map<String, Long> rowCounts, int warnings) {}

  public Report run() {
    Path output = properties.output().toAbsolutePath();
    Path tmp = output.resolveSibling(output.getFileName() + ".tmp");
    try {
      Files.createDirectories(output.getParent());
      Files.deleteIfExists(tmp);
      Files.deleteIfExists(tmp.resolveSibling(tmp.getFileName() + ".wal"));
      Build build = new Build();
      Map<String, Long> counts;
      try (DuckDbWriter db = new DuckDbWriter(tmp.toString(), json)) {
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

    void writeTo(DuckDbWriter db) {
      loadDataDragon();
      loadTeams();
      loadPlayers();
      loadGames();
      db.insert("times", teams);
      db.insert("jogadores", players);
      db.insert("campeoes", champions.values());
      db.insert("itens", items.values());
      db.insert("partidas", games);
      db.insert("estatisticas_time_partida", teamStats);
      db.insert("estatisticas_jogador_partida", playerStats);
    }

    private void loadDataDragon() {
      List<String> versions = raw.ddragonVersions();
      String latest = versions.get(versions.size() - 1);
      JsonNode titles = raw.ddragon(latest, "pt_BR", "champion.json").path("data");
      for (JsonNode champion : raw.ddragon(latest, "en_US", "champion.json").path("data")) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("id", Integer.parseInt(champion.path("key").asText()));
        row.put("chave", champion.path("id").asText());
        row.put("nome", champion.path("name").asText());
        row.put("titulo", titles.path(champion.path("id").asText()).path("title").asText(null));
        List<String> tags = new ArrayList<>();
        champion.path("tags").forEach(tag -> tags.add(tag.asText()));
        row.put("classes", tags);
        champions.put((Integer) row.get("id"), row);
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
                  "nome",
                  portuguese
                      .path(entry.getKey())
                      .path("name")
                      .asText(entry.getValue().path("name").asText()));
              row.put("nome_en", entry.getValue().path("name").asText());
              row.put("preco_total", entry.getValue().path("gold").path("total").asInt());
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
      for (TransformProperties.Organization mapping : properties.organizacoes()) {
        organizations.put(lower(mapping.time()), mapping.organizacao());
      }
      List<Map<String, String>> rows = new ArrayList<>(raw.cargo("teams"));
      rows.sort(Comparator.comparing(row -> row.get("Name").toLowerCase(Locale.ROOT)));
      int id = 1;
      for (Map<String, String> row : rows) {
        Map<String, Object> team = new LinkedHashMap<>();
        team.put("id", id);
        team.put("nome", row.get("Name"));
        team.put("sigla", blankToNull(row.get("Short")));
        team.put("pais", blankToNull(row.get("Location")));
        String organization = organizations.remove(lower(row.get("Name")));
        team.put("organizacao", organization != null ? organization : row.get("Name"));
        team.put("pagina_leaguepedia", row.get("OverviewPage"));
        teams.add(team);
        teamIds.put(lower(row.get("OverviewPage")), id);
        teamIds.putIfAbsent(lower(row.get("Name")), id);
        id++;
      }
      if (!organizations.isEmpty()) {
        throw new IllegalStateException(
            "transform.organizacoes names teams that are not in the data: "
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
            .merge(role(row.get("Role")), 1L, Long::sum);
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
        player.put("nick", info != null && !info.get("ID").isBlank() ? info.get("ID") : page);
        player.put("nome_real", info == null ? null : blankToNull(unescapeHtml(info.get("Name"))));
        player.put("pais", info == null ? null : blankToNull(info.get("Country")));
        String birth = info == null ? null : blankToNull(info.get("Birthdate"));
        player.put("data_nascimento", birth == null ? null : LocalDate.parse(birth));
        player.put(
            "funcao_principal",
            rolesByPage.get(page).entrySet().stream()
                .max(
                    Map.Entry.<String, Long>comparingByValue()
                        .thenComparing(Map.Entry.comparingByKey()))
                .orElseThrow()
                .getKey());
        player.put("pagina_leaguepedia", page);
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
              raw.game(id),
              raw.timeline(id));
        } catch (RuntimeException e) {
          throw new IllegalStateException("Game " + id + " (" + gameId + "): " + e.getMessage(), e);
        }
      }
    }

    private void addGame(
        String id,
        Map<String, String> game,
        Map<String, String> tournament,
        Map<String, String> serie,
        List<Map<String, String>> scoreboard,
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
      row.put("serie_id", game.get("MatchId"));
      row.put("jogo_na_serie", Integer.parseInt(game.get("NGameInMatch")));
      row.put("melhor_de", serie == null ? null : parseIntOrNull(serie.get("BestOf")));
      row.put("liga", properties.liga());
      row.put("torneio", tournament.get("Name"));
      row.put("ano", Integer.parseInt(tournament.get("Year")));
      row.put("split", Integer.parseInt(tournament.get("SplitNumber")));
      row.put("playoffs", "1".equals(tournament.get("IsPlayoffs")));
      row.put("rodada", serie == null ? null : blankToNull(serie.get("Tab")));
      row.put("data_hora_utc", game.get("DateTimeUTC"));
      row.put("patch", blankToNull(game.get("Patch")));
      row.put("versao_jogo", riot.path("gameVersion").asText(null));
      row.put("duracao_segundos", requiredInt(riot, "gameDuration"));
      row.put("time_azul_id", blue);
      row.put("time_vermelho_id", red);
      row.put("vencedor_id", blueWon ? blue : red);
      games.add(row);

      Dragons dragons = Dragons.from(timeline);
      teamStats.add(teamRow(id, riot, 100, blue, red, dragons));
      teamStats.add(teamRow(id, riot, 200, red, blue, dragons));

      JsonNode participants = riot.path("participants");
      for (Map<String, String> player : scoreboard) {
        int side = Integer.parseInt(player.get("Side"));
        int index = (side - 1) * 5 + Integer.parseInt(player.get("RoleNumber")) - 1;
        playerStats.add(
            playerRow(
                id,
                player,
                participants.path(index),
                side == 1 ? blue : red,
                side == 1 ? red : blue));
      }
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
      row.put("partida_id", gameId);
      row.put("time_id", team);
      row.put("adversario_id", opponent);
      row.put("lado", riotTeamId == 100 ? "azul" : "vermelho");
      row.put("venceu", riotTeam(riot, riotTeamId).path("win").asBoolean());
      row.put("abates", objectives.path("champion").path("kills").asInt());
      row.put("mortes", deaths);
      row.put("assistencias", assists);
      row.put("ouro", gold);
      row.put("torres", objectives.path("tower").path("kills").asInt());
      row.put("inibidores", objectives.path("inhibitor").path("kills").asInt());
      row.put("dragoes", elemental);
      row.put("dragoes_anciao", elder);
      row.put("alma_tipo", dragons.soulTeam == riotTeamId ? dragons.soulName : null);
      row.put("baroes", objectives.path("baron").path("kills").asInt());
      row.put("arautos", objectives.path("riftHerald").path("kills").asInt());
      row.put("vastilarvas", objectives.path("horde").path("kills").asInt());
      // Atakhan only exists from 2025; absent means none.
      row.put("atakhans", objectives.path("atakhan").path("kills").asInt(0));
      row.put("primeiro_sangue", objectives.path("champion").path("first").asBoolean());
      row.put("primeira_torre", objectives.path("tower").path("first").asBoolean());
      row.put("primeiro_dragao", objectives.path("dragon").path("first").asBoolean());
      row.put("primeiro_barao", objectives.path("baron").path("first").asBoolean());
      row.put("primeiro_inibidor", objectives.path("inhibitor").path("first").asBoolean());
      return row;
    }

    private Map<String, Object> playerRow(
        String gameId, Map<String, String> player, JsonNode p, int team, int opponent) {
      int championId = requiredInt(p, "championId");
      Map<String, Object> champion = champions.get(championId);
      if (champion == null) {
        throw new IllegalStateException("Unknown champion id " + championId);
      }
      String championName = (String) champion.get("nome");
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
      row.put("partida_id", gameId);
      row.put("jogador_id", playerIdByLink.get(player.get("Link")));
      row.put("time_id", team);
      row.put("adversario_id", opponent);
      row.put("funcao", role(player.get("Role")));
      row.put("lado", "1".equals(player.get("Side")) ? "azul" : "vermelho");
      row.put("venceu", p.path("win").asBoolean());
      row.put("campeao_id", championId);
      row.put("campeao", championName);
      row.put("abates", requiredInt(p, "kills"));
      row.put("mortes", requiredInt(p, "deaths"));
      row.put("assistencias", requiredInt(p, "assists"));
      row.put("ouro", requiredInt(p, "goldEarned"));
      row.put("ouro_gasto", requiredInt(p, "goldSpent"));
      row.put("cs", requiredInt(p, "totalMinionsKilled") + requiredInt(p, "neutralMinionsKilled"));
      row.put("cs_selva", requiredInt(p, "neutralMinionsKilled"));
      row.put("nivel", requiredInt(p, "champLevel"));
      row.put("dano_campeoes", requiredInt(p, "totalDamageDealtToChampions"));
      row.put("dano_fisico_campeoes", requiredInt(p, "physicalDamageDealtToChampions"));
      row.put("dano_magico_campeoes", requiredInt(p, "magicDamageDealtToChampions"));
      row.put("dano_verdadeiro_campeoes", requiredInt(p, "trueDamageDealtToChampions"));
      row.put("dano_total", requiredInt(p, "totalDamageDealt"));
      row.put("dano_recebido", requiredInt(p, "totalDamageTaken"));
      row.put("dano_mitigado", requiredInt(p, "damageSelfMitigated"));
      row.put("dano_torres", requiredInt(p, "damageDealtToTurrets"));
      row.put("dano_objetivos", requiredInt(p, "damageDealtToObjectives"));
      row.put("cura", requiredInt(p, "totalHeal"));
      row.put("cura_aliados", requiredInt(p, "totalHealsOnTeammates"));
      row.put("escudo_aliados", requiredInt(p, "totalDamageShieldedOnTeammates"));
      row.put("tempo_cc_segundos", requiredInt(p, "timeCCingOthers"));
      row.put("placar_visao", requiredInt(p, "visionScore"));
      row.put("wards_colocadas", requiredInt(p, "wardsPlaced"));
      row.put("wards_destruidas", requiredInt(p, "wardsKilled"));
      row.put("control_wards_compradas", requiredInt(p, "visionWardsBoughtInGame"));
      row.put("abates_duplos", requiredInt(p, "doubleKills"));
      row.put("abates_triplos", requiredInt(p, "tripleKills"));
      row.put("abates_quadruplos", requiredInt(p, "quadraKills"));
      row.put("pentakills", requiredInt(p, "pentaKills"));
      row.put("maior_sequencia_abates", requiredInt(p, "largestKillingSpree"));
      row.put("abates_solo", optionalInt(challenges, "soloKills"));
      row.put("primeiro_sangue_abate", requiredBoolean(p, "firstBloodKill"));
      row.put("primeiro_sangue_assistencia", requiredBoolean(p, "firstBloodAssist"));
      row.put("primeira_torre_abate", requiredBoolean(p, "firstTowerKill"));
      row.put("primeira_torre_assistencia", requiredBoolean(p, "firstTowerAssist"));
      row.put("torres_destruidas", requiredInt(p, "turretKills"));
      row.put("placas_torre", optionalInt(challenges, "turretPlatesTaken"));
      row.put("objetivos_roubados", requiredInt(p, "objectivesStolen"));
      row.put(
          "participacao_abates",
          challenges.path("killParticipation").isNumber()
              ? challenges.path("killParticipation").asDouble()
              : null);
      row.put("vantagem_maxima_cs", optionalInt(challenges, "maxCsAdvantageOnLaneOpponent"));
      row.put("tempo_morto_segundos", requiredInt(p, "totalTimeSpentDead"));
      row.put("itens", inventory);
      int trinket = requiredInt(p, "item6");
      row.put("trinket", trinket == 0 ? null : trinket);
      row.put(
          "runa_principal",
          runes.get(styles.path(0).path("selections").path(0).path("perk").asInt()));
      row.put("arvore_primaria", runes.get(styles.path(0).path("style").asInt()));
      row.put("arvore_secundaria", runes.get(styles.path(1).path("style").asInt()));
      String spells = blankToNull(player.get("SummonerSpells"));
      row.put(
          "feiticos",
          spells == null ? null : Arrays.stream(spells.split(",")).map(String::strip).toList());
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
              elder.merge(team, 1, Integer::sum);
            } else if (elemental.merge(team, 1, Integer::sum) == 4 && soulTeam == 0) {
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

  private static String role(String leaguepediaRole) {
    String role = ROLES.get(leaguepediaRole);
    if (role == null) {
      throw new IllegalStateException("Unknown role " + leaguepediaRole);
    }
    return role;
  }

  private static int requiredInt(JsonNode node, String field) {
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
