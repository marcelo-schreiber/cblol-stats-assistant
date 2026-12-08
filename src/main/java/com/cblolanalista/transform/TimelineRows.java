package com.cblolanalista.transform;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Rows for game_events, player_frames and item_purchases from one game's Riot timeline, checked
 * against the end-of-game totals of the match JSON: kills, deaths and assists per player,
 * objectives and structures per team, and who drew first blood. A mismatch throws.
 */
final class TimelineRows {

  /** A Riot participant (1 to 10) resolved to the database ids. */
  record Participant(int playerId, int teamId, String role) {}

  private static final Map<String, String> MONSTERS =
      Map.of(
          "DRAGON", "dragon",
          "BARON_NASHOR", "baron",
          "RIFTHERALD", "rift_herald",
          "HORDE", "void_grub",
          "ATAKHAN", "atakhan");

  private static final Map<String, String> DRAGONS =
      Map.of(
          "FIRE_DRAGON", "Infernal",
          "EARTH_DRAGON", "Mountain",
          "WATER_DRAGON", "Ocean",
          "AIR_DRAGON", "Cloud",
          "HEXTECH_DRAGON", "Hextech",
          "CHEMTECH_DRAGON", "Chemtech",
          "ELDER_DRAGON", "Elder");

  private static final Map<String, String> TOWERS =
      Map.of(
          "OUTER_TURRET", "outer",
          "INNER_TURRET", "inner",
          "BASE_TURRET", "base",
          "NEXUS_TURRET", "nexus");

  private static final Map<String, String> LANES =
      Map.of("TOP_LANE", "top", "MID_LANE", "mid", "BOT_LANE", "bot");

  /** Riot objective names in the match JSON, per event type of game_events. */
  private static final Map<String, String> OBJECTIVES =
      Map.of(
          "kill", "champion",
          "dragon", "dragon",
          "baron", "baron",
          "rift_herald", "riftHerald",
          "void_grub", "horde",
          "atakhan", "atakhan",
          "tower", "tower",
          "inhibitor", "inhibitor");

  /** A minute frame must be this close to its minute mark (the Riot frames drift ~1 s). */
  private static final long FRAME_TOLERANCE_MS = 5_000;

  final List<Map<String, Object>> events = new ArrayList<>();
  final List<Map<String, Object>> frames = new ArrayList<>();
  final List<Map<String, Object>> purchases = new ArrayList<>();

  /** Purchase undos without a matching earlier purchase (none in the 2025 data). */
  int unmatchedUndos;

  private final String gameId;
  private final Map<Integer, Participant> participants;
  private final Map<Integer, Integer> teamIds;

  /**
   * @param participants Riot participantId to database ids
   * @param teamIds Riot teamId (100 blue, 200 red) to teams.id
   */
  TimelineRows(
      String gameId, Map<Integer, Participant> participants, Map<Integer, Integer> teamIds) {
    this.gameId = gameId;
    this.participants = participants;
    this.teamIds = teamIds;
  }

  TimelineRows read(JsonNode timeline, JsonNode riot) {
    JsonNode allFrames = timeline.path("frames");
    if (allFrames.isEmpty()) {
      throw new IllegalStateException("Timeline has no frames");
    }
    boolean firstKill = true;
    for (JsonNode frame : allFrames) {
      for (JsonNode event : frame.path("events")) {
        switch (event.path("type").asText()) {
          case "CHAMPION_KILL" -> {
            addKill(event, firstKill);
            firstKill = false;
          }
          case "ELITE_MONSTER_KILL" -> addMonster(event);
          case "BUILDING_KILL" -> addBuilding(event);
          case "TURRET_PLATE_DESTROYED" -> addPlate(event);
          case "ITEM_PURCHASED" -> addPurchase(event);
          case "ITEM_UNDO" -> undoPurchase(event);
          default -> {
            // Wards, level ups, skills, sales and pauses stay in raw/ only.
          }
        }
      }
    }
    addFrames(allFrames);
    check(riot);
    return this;
  }

  private void addKill(JsonNode event, boolean firstBlood) {
    int killer = event.path("killerId").asInt();
    Participant victim = participant(event.path("victimId").asInt(), "victimId");
    Map<String, Object> row = event(event, "kill", null);
    // An execution (death to a tower or minion) has killerId 0: the kill goes to the other team.
    row.put(
        "team_id",
        killer == 0 ? opponent(victim.teamId()) : participant(killer, "killerId").teamId());
    row.put("player_id", killer == 0 ? null : participant(killer, "killerId").playerId());
    row.put("victim_player_id", victim.playerId());
    row.put("first_blood", firstBlood);
    row.put("bounty_gold", event.path("bounty").asInt(0));
    row.put("shutdown_gold", event.path("shutdownBounty").asInt(0));
    finish(row, event, null);
  }

  private void addMonster(JsonNode event) {
    String type = known(MONSTERS, event.path("monsterType").asText(), "monster type");
    String subtype =
        "dragon".equals(type)
            ? known(DRAGONS, event.path("monsterSubType").asText(), "dragon type")
            : null;
    Map<String, Object> row = event(event, type, subtype);
    row.put("team_id", team(event.path("killerTeamId").asInt()));
    row.put("player_id", playerOrNull(event.path("killerId").asInt()));
    finish(row, event, null);
  }

  private void addBuilding(JsonNode event) {
    String building = event.path("buildingType").asText();
    String type =
        switch (building) {
          case "TOWER_BUILDING" -> "tower";
          case "INHIBITOR_BUILDING" -> "inhibitor";
          default -> throw new IllegalStateException("Unknown building type " + building);
        };
    String subtype =
        "tower".equals(type) ? known(TOWERS, event.path("towerType").asText(), "tower type") : null;
    Map<String, Object> row = event(event, type, subtype);
    // teamId is the team that lost the structure.
    row.put("team_id", opponent(team(event.path("teamId").asInt())));
    row.put("player_id", playerOrNull(event.path("killerId").asInt()));
    finish(row, event, known(LANES, event.path("laneType").asText(), "lane"));
  }

  private void addPlate(JsonNode event) {
    Map<String, Object> row = event(event, "turret_plate", null);
    row.put("team_id", opponent(team(event.path("teamId").asInt())));
    row.put("player_id", playerOrNull(event.path("killerId").asInt()));
    finish(row, event, known(LANES, event.path("laneType").asText(), "lane"));
  }

  /** Starts a game_events row with the columns every event has, in schema order. */
  private Map<String, Object> event(JsonNode event, String type, String subtype) {
    Map<String, Object> row = new LinkedHashMap<>();
    row.put("game_id", gameId);
    row.put("game_time_seconds", seconds(event));
    row.put("event_type", type);
    row.put("subtype", subtype);
    row.put("team_id", null);
    row.put("player_id", null);
    row.put("victim_player_id", null);
    row.put("assisting_player_ids", null);
    row.put("lane", null);
    row.put("first_blood", false);
    row.put("bounty_gold", null);
    row.put("shutdown_gold", null);
    return row;
  }

  private void finish(Map<String, Object> row, JsonNode event, String lane) {
    List<Integer> assists = new ArrayList<>();
    for (JsonNode id : event.path("assistingParticipantIds")) {
      assists.add(participant(id.asInt(), "assistingParticipantIds").playerId());
    }
    row.put("assisting_player_ids", assists);
    row.put("lane", lane);
    JsonNode position = event.path("position");
    row.put("position_x", position.path("x").isNumber() ? position.path("x").asInt() : null);
    row.put("position_y", position.path("y").isNumber() ? position.path("y").asInt() : null);
    events.add(row);
  }

  private void addPurchase(JsonNode event) {
    Participant buyer = participant(event.path("participantId").asInt(), "participantId");
    Map<String, Object> row = new LinkedHashMap<>();
    row.put("game_id", gameId);
    row.put("player_id", buyer.playerId());
    row.put("team_id", buyer.teamId());
    row.put("game_time_seconds", seconds(event));
    row.put("item_id", event.path("itemId").asInt());
    purchases.add(row);
  }

  /**
   * An undo with beforeId = item and afterId = 0 takes back that player's latest purchase of the
   * item. The other undo (beforeId = 0) takes back a sale, which is not modelled.
   */
  private void undoPurchase(JsonNode event) {
    int item = event.path("beforeId").asInt();
    if (item == 0 || event.path("afterId").asInt() != 0) {
      return;
    }
    int player = participant(event.path("participantId").asInt(), "participantId").playerId();
    int time = seconds(event);
    for (int i = purchases.size() - 1; i >= 0; i--) {
      Map<String, Object> purchase = purchases.get(i);
      if (purchase.get("player_id").equals(player)
          && purchase.get("item_id").equals(item)
          && (Integer) purchase.get("game_time_seconds") <= time) {
        purchases.remove(i);
        return;
      }
    }
    unmatchedUndos++;
  }

  /** One row per player per complete minute. The last frame is the end of the game: skipped. */
  private void addFrames(JsonNode allFrames) {
    for (int minute = 0; minute < allFrames.size() - 1; minute++) {
      JsonNode frame = allFrames.path(minute);
      long drift = Math.abs(frame.path("timestamp").asLong() - minute * 60_000L);
      if (drift > FRAME_TOLERANCE_MS) {
        throw new IllegalStateException(
            "Frame %d is %d ms away from minute %d".formatted(minute, drift, minute));
      }
      for (Map.Entry<Integer, Participant> entry : participants.entrySet()) {
        JsonNode state = frame.path("participantFrames").path(String.valueOf(entry.getKey()));
        if (state.isMissingNode()) {
          throw new IllegalStateException(
              "Frame %d has no participant %d".formatted(minute, entry.getKey()));
        }
        Participant p = entry.getValue();
        int jungle = Transformer.requiredInt(state, "jungleMinionsKilled");
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("game_id", gameId);
        row.put("player_id", p.playerId());
        row.put("team_id", p.teamId());
        row.put("role", p.role());
        row.put("minute", minute);
        row.put("total_gold", Transformer.requiredInt(state, "totalGold"));
        row.put("current_gold", Transformer.requiredInt(state, "currentGold"));
        row.put("xp", Transformer.requiredInt(state, "xp"));
        row.put("level", Transformer.requiredInt(state, "level"));
        row.put("cs", Transformer.requiredInt(state, "minionsKilled") + jungle);
        row.put("jungle_cs", jungle);
        row.put(
            "damage_to_champions",
            Transformer.requiredInt(state.path("damageStats"), "totalDamageDoneToChampions"));
        frames.add(row);
      }
    }
    String lastType = "";
    for (JsonNode event : allFrames.path(allFrames.size() - 1).path("events")) {
      lastType = event.path("type").asText();
    }
    if (!"GAME_END".equals(lastType)) {
      throw new IllegalStateException("The last timeline frame does not end with GAME_END");
    }
  }

  /** The timeline must add up to the totals of the match JSON. */
  private void check(JsonNode riot) {
    Map<Integer, int[]> byPlayer = new HashMap<>();
    Map<String, Integer> byTeamAndType = new HashMap<>();
    Integer firstBloodKiller = null;
    for (Map<String, Object> row : events) {
      String type = (String) row.get("event_type");
      if (!"turret_plate".equals(type)) {
        byTeamAndType.merge(row.get("team_id") + "/" + type, 1, Integer::sum);
      }
      if ("kill".equals(type)) {
        if (row.get("player_id") instanceof Integer killer) {
          byPlayer.computeIfAbsent(killer, k -> new int[3])[0]++;
        }
        byPlayer.computeIfAbsent((Integer) row.get("victim_player_id"), k -> new int[3])[1]++;
        @SuppressWarnings("unchecked")
        List<Integer> assists = (List<Integer>) row.get("assisting_player_ids");
        assists.forEach(id -> byPlayer.computeIfAbsent(id, k -> new int[3])[2]++);
        if (Boolean.TRUE.equals(row.get("first_blood"))) {
          firstBloodKiller = (Integer) row.get("player_id");
        }
      }
    }
    Integer riotFirstBlood = null;
    for (JsonNode p : riot.path("participants")) {
      Participant participant = participant(p.path("participantId").asInt(), "participantId");
      int[] counted = byPlayer.getOrDefault(participant.playerId(), new int[3]);
      int[] expected = {
        Transformer.requiredInt(p, "kills"),
        Transformer.requiredInt(p, "deaths"),
        Transformer.requiredInt(p, "assists")
      };
      if (counted[0] != expected[0] || counted[1] != expected[1] || counted[2] != expected[2]) {
        throw new IllegalStateException(
            "Timeline gives participant %d %d/%d/%d, the match JSON says %d/%d/%d"
                .formatted(
                    p.path("participantId").asInt(),
                    counted[0],
                    counted[1],
                    counted[2],
                    expected[0],
                    expected[1],
                    expected[2]));
      }
      if (p.path("firstBloodKill").asBoolean()) {
        riotFirstBlood = participant.playerId();
      }
    }
    if (!Objects.equals(firstBloodKiller, riotFirstBlood)) {
      throw new IllegalStateException(
          "First kill of the timeline is by player %s, the match JSON says %s"
              .formatted(firstBloodKiller, riotFirstBlood));
    }
    for (JsonNode team : riot.path("teams")) {
      int teamId = team(team.path("teamId").asInt());
      OBJECTIVES.forEach((type, objective) -> {
        int expected = team.path("objectives").path(objective).path("kills").asInt(0);
        int counted = byTeamAndType.getOrDefault(teamId + "/" + type, 0);
        if (counted != expected) {
          throw new IllegalStateException(
              "Timeline gives team %d %d %s events, the match JSON says %d"
                  .formatted(team.path("teamId").asInt(), counted, type, expected));
        }
      });
    }
  }

  private Participant participant(int id, String field) {
    Participant p = participants.get(id);
    if (p == null) {
      throw new IllegalStateException("Unknown participant %d in %s".formatted(id, field));
    }
    return p;
  }

  /** killerId of a monster or structure: 1 to 10 is a player, anything else (minions) is null. */
  private Integer playerOrNull(int killer) {
    Participant p = participants.get(killer);
    return p == null ? null : p.playerId();
  }

  private int team(int riotTeamId) {
    Integer id = teamIds.get(riotTeamId);
    if (id == null) {
      throw new IllegalStateException("Unknown Riot team " + riotTeamId);
    }
    return id;
  }

  private int opponent(int teamId) {
    return teamIds.values().stream()
        .filter(id -> id != teamId)
        .findFirst()
        .orElseThrow(() -> new IllegalStateException("No opponent for team " + teamId));
  }

  private static int seconds(JsonNode event) {
    return (int) (event.path("timestamp").asLong() / 1000);
  }

  private static String known(Map<String, String> names, String riotName, String what) {
    String name = names.get(riotName);
    if (name == null) {
      throw new IllegalStateException("Unknown " + what + " '" + riotName + "'");
    }
    return name;
  }
}
