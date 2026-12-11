package com.cblolz.transform;

import static com.cblolz.transform.Column.bool;
import static com.cblolz.transform.Column.date;
import static com.cblolz.transform.Column.decimal;
import static com.cblolz.transform.Column.integer;
import static com.cblolz.transform.Column.integerList;
import static com.cblolz.transform.Column.timestamp;
import static com.cblolz.transform.Column.varchar;
import static com.cblolz.transform.Column.varcharList;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;

/**
 * The tables the transformer writes, column by column, in {@code db/schema.sql}'s order and types.
 * A row is filled through these constants ({@code row.set(Games.DURATION_SECONDS, 1834)}), so a
 * value of the wrong Java type does not compile, and {@link DuckDbWriter} checks each table against
 * the schema (names, order, types) before writing: a column added, renamed or retyped in one place
 * and not the other fails at once. Keep it in step with schema.sql by hand.
 */
final class Tables {

  private Tables() {}

  /** {@code teams}. */
  static final class Teams {
    static final Column<Integer> ID = integer("id");
    static final Column<String> NAME = varchar("name");
    static final Column<String> SHORT_NAME = varchar("short_name", true);
    static final Column<String> COUNTRY = varchar("country", true);
    static final Column<String> ORGANIZATION = varchar("organization");
    static final Column<String> LEAGUEPEDIA_PAGE = varchar("leaguepedia_page");

    static final Table TABLE =
        new Table("teams", ID, NAME, SHORT_NAME, COUNTRY, ORGANIZATION, LEAGUEPEDIA_PAGE);

    private Teams() {}
  }

  /** {@code players}. */
  static final class Players {
    static final Column<Integer> ID = integer("id");
    static final Column<String> NICKNAME = varchar("nickname");
    static final Column<String> REAL_NAME = varchar("real_name", true);
    static final Column<String> COUNTRY = varchar("country", true);
    static final Column<LocalDate> BIRTH_DATE = date("birth_date", true);
    static final Column<String> MAIN_ROLE = varchar("main_role", true);
    static final Column<String> LEAGUEPEDIA_PAGE = varchar("leaguepedia_page");

    static final Table TABLE =
        new Table(
            "players", ID, NICKNAME, REAL_NAME, COUNTRY, BIRTH_DATE, MAIN_ROLE, LEAGUEPEDIA_PAGE);

    private Players() {}
  }

  /** {@code champions}. */
  static final class Champions {
    static final Column<Integer> ID = integer("id");
    static final Column<String> DDRAGON_KEY = varchar("ddragon_key");
    static final Column<String> NAME = varchar("name");
    static final Column<String> TITLE = varchar("title", true);
    static final Column<List<String>> CLASSES = varcharList("classes", true);

    static final Table TABLE = new Table("champions", ID, DDRAGON_KEY, NAME, TITLE, CLASSES);

    private Champions() {}
  }

  /** {@code items}. */
  static final class Items {
    static final Column<Integer> ID = integer("id");
    static final Column<String> NAME_PT = varchar("name_pt");
    static final Column<String> NAME_EN = varchar("name_en", true);
    static final Column<Integer> TOTAL_COST = integer("total_cost", true);

    static final Table TABLE = new Table("items", ID, NAME_PT, NAME_EN, TOTAL_COST);

    private Items() {}
  }

  /** {@code games}. */
  static final class Games {
    static final Column<String> ID = varchar("id");
    static final Column<String> SERIES_ID = varchar("series_id");
    static final Column<Integer> GAME_IN_SERIES = integer("game_in_series");
    static final Column<Integer> BEST_OF = integer("best_of", true);
    static final Column<String> LEAGUE = varchar("league");
    static final Column<String> TOURNAMENT = varchar("tournament");
    static final Column<Integer> YEAR = integer("year");
    static final Column<Integer> SPLIT = integer("split");
    static final Column<Boolean> PLAYOFFS = bool("playoffs");
    static final Column<String> ROUND_NAME = varchar("round_name", true);
    static final Column<LocalDateTime> START_TIME_UTC = timestamp("start_time_utc");
    static final Column<String> PATCH = varchar("patch", true);
    static final Column<String> GAME_VERSION = varchar("game_version", true);
    static final Column<Integer> DURATION_SECONDS = integer("duration_seconds");
    static final Column<Integer> BLUE_TEAM_ID = integer("blue_team_id");
    static final Column<Integer> RED_TEAM_ID = integer("red_team_id");
    static final Column<Integer> WINNER_TEAM_ID = integer("winner_team_id");

    static final Table TABLE =
        new Table(
            "games",
            ID,
            SERIES_ID,
            GAME_IN_SERIES,
            BEST_OF,
            LEAGUE,
            TOURNAMENT,
            YEAR,
            SPLIT,
            PLAYOFFS,
            ROUND_NAME,
            START_TIME_UTC,
            PATCH,
            GAME_VERSION,
            DURATION_SECONDS,
            BLUE_TEAM_ID,
            RED_TEAM_ID,
            WINNER_TEAM_ID);

    private Games() {}
  }

  /** {@code team_game_stats}. */
  static final class TeamGameStats {
    static final Column<String> GAME_ID = varchar("game_id");
    static final Column<Integer> TEAM_ID = integer("team_id");
    static final Column<Integer> OPPONENT_TEAM_ID = integer("opponent_team_id");
    static final Column<String> SIDE = varchar("side");
    static final Column<Boolean> WIN = bool("win");
    static final Column<Integer> KILLS = integer("kills");
    static final Column<Integer> DEATHS = integer("deaths");
    static final Column<Integer> ASSISTS = integer("assists");
    static final Column<Integer> GOLD = integer("gold");
    static final Column<Integer> TOWERS = integer("towers");
    static final Column<Integer> INHIBITORS = integer("inhibitors");
    static final Column<Integer> DRAGONS = integer("dragons");
    static final Column<Integer> ELDER_DRAGONS = integer("elder_dragons");
    static final Column<String> DRAGON_SOUL = varchar("dragon_soul", true);
    static final Column<Integer> BARONS = integer("barons");
    static final Column<Integer> RIFT_HERALDS = integer("rift_heralds");
    static final Column<Integer> VOID_GRUBS = integer("void_grubs");
    static final Column<Integer> ATAKHANS = integer("atakhans");
    static final Column<Boolean> FIRST_BLOOD = bool("first_blood");
    static final Column<Boolean> FIRST_TOWER = bool("first_tower");
    static final Column<Boolean> FIRST_DRAGON = bool("first_dragon");
    static final Column<Boolean> FIRST_BARON = bool("first_baron");
    static final Column<Boolean> FIRST_INHIBITOR = bool("first_inhibitor");

    static final Table TABLE =
        new Table(
            "team_game_stats",
            GAME_ID,
            TEAM_ID,
            OPPONENT_TEAM_ID,
            SIDE,
            WIN,
            KILLS,
            DEATHS,
            ASSISTS,
            GOLD,
            TOWERS,
            INHIBITORS,
            DRAGONS,
            ELDER_DRAGONS,
            DRAGON_SOUL,
            BARONS,
            RIFT_HERALDS,
            VOID_GRUBS,
            ATAKHANS,
            FIRST_BLOOD,
            FIRST_TOWER,
            FIRST_DRAGON,
            FIRST_BARON,
            FIRST_INHIBITOR);

    private TeamGameStats() {}
  }

  /** {@code player_game_stats}. */
  static final class PlayerGameStats {
    static final Column<String> GAME_ID = varchar("game_id");
    static final Column<Integer> PLAYER_ID = integer("player_id");
    static final Column<Integer> TEAM_ID = integer("team_id");
    static final Column<Integer> OPPONENT_TEAM_ID = integer("opponent_team_id");
    static final Column<String> ROLE = varchar("role");
    static final Column<String> SIDE = varchar("side");
    static final Column<Boolean> WIN = bool("win");
    static final Column<Integer> CHAMPION_ID = integer("champion_id");
    static final Column<String> CHAMPION = varchar("champion");
    static final Column<Integer> KILLS = integer("kills");
    static final Column<Integer> DEATHS = integer("deaths");
    static final Column<Integer> ASSISTS = integer("assists");
    static final Column<Integer> GOLD = integer("gold");
    static final Column<Integer> GOLD_SPENT = integer("gold_spent");
    static final Column<Integer> CS = integer("cs");
    static final Column<Integer> JUNGLE_CS = integer("jungle_cs");
    static final Column<Integer> CHAMPION_LEVEL = integer("champion_level");
    static final Column<Integer> DAMAGE_TO_CHAMPIONS = integer("damage_to_champions");
    static final Column<Integer> PHYSICAL_DAMAGE_TO_CHAMPIONS =
        integer("physical_damage_to_champions");
    static final Column<Integer> MAGIC_DAMAGE_TO_CHAMPIONS = integer("magic_damage_to_champions");
    static final Column<Integer> TRUE_DAMAGE_TO_CHAMPIONS = integer("true_damage_to_champions");
    static final Column<Integer> TOTAL_DAMAGE = integer("total_damage");
    static final Column<Integer> DAMAGE_TAKEN = integer("damage_taken");
    static final Column<Integer> DAMAGE_MITIGATED = integer("damage_mitigated");
    static final Column<Integer> DAMAGE_TO_TOWERS = integer("damage_to_towers");
    static final Column<Integer> DAMAGE_TO_OBJECTIVES = integer("damage_to_objectives");
    static final Column<Integer> HEALING = integer("healing");
    static final Column<Integer> ALLY_HEALING = integer("ally_healing");
    static final Column<Integer> ALLY_SHIELDING = integer("ally_shielding");
    static final Column<Integer> CC_TIME_SECONDS = integer("cc_time_seconds");
    static final Column<Integer> VISION_SCORE = integer("vision_score");
    static final Column<Integer> WARDS_PLACED = integer("wards_placed");
    static final Column<Integer> WARDS_KILLED = integer("wards_killed");
    static final Column<Integer> CONTROL_WARDS_BOUGHT = integer("control_wards_bought");
    static final Column<Integer> DOUBLE_KILLS = integer("double_kills");
    static final Column<Integer> TRIPLE_KILLS = integer("triple_kills");
    static final Column<Integer> QUADRA_KILLS = integer("quadra_kills");
    static final Column<Integer> PENTA_KILLS = integer("penta_kills");
    static final Column<Integer> LARGEST_KILLING_SPREE = integer("largest_killing_spree");
    static final Column<Integer> SOLO_KILLS = integer("solo_kills", true);
    static final Column<Boolean> FIRST_BLOOD_KILL = bool("first_blood_kill");
    static final Column<Boolean> FIRST_BLOOD_ASSIST = bool("first_blood_assist");
    static final Column<Boolean> FIRST_TOWER_KILL = bool("first_tower_kill");
    static final Column<Boolean> FIRST_TOWER_ASSIST = bool("first_tower_assist");
    static final Column<Integer> TURRET_KILLS = integer("turret_kills");
    static final Column<Integer> TURRET_PLATES = integer("turret_plates", true);
    static final Column<Integer> OBJECTIVES_STOLEN = integer("objectives_stolen");
    static final Column<Double> KILL_PARTICIPATION = decimal("kill_participation", true);
    static final Column<Integer> MAX_CS_ADVANTAGE = integer("max_cs_advantage", true);
    static final Column<Integer> TIME_DEAD_SECONDS = integer("time_dead_seconds");
    static final Column<List<Integer>> ITEMS = integerList("items");
    static final Column<Integer> TRINKET = integer("trinket", true);
    static final Column<String> KEYSTONE = varchar("keystone", true);
    static final Column<String> PRIMARY_RUNE_TREE = varchar("primary_rune_tree", true);
    static final Column<String> SECONDARY_RUNE_TREE = varchar("secondary_rune_tree", true);
    static final Column<List<String>> SUMMONER_SPELLS = varcharList("summoner_spells", true);

    static final Table TABLE =
        new Table(
            "player_game_stats",
            GAME_ID,
            PLAYER_ID,
            TEAM_ID,
            OPPONENT_TEAM_ID,
            ROLE,
            SIDE,
            WIN,
            CHAMPION_ID,
            CHAMPION,
            KILLS,
            DEATHS,
            ASSISTS,
            GOLD,
            GOLD_SPENT,
            CS,
            JUNGLE_CS,
            CHAMPION_LEVEL,
            DAMAGE_TO_CHAMPIONS,
            PHYSICAL_DAMAGE_TO_CHAMPIONS,
            MAGIC_DAMAGE_TO_CHAMPIONS,
            TRUE_DAMAGE_TO_CHAMPIONS,
            TOTAL_DAMAGE,
            DAMAGE_TAKEN,
            DAMAGE_MITIGATED,
            DAMAGE_TO_TOWERS,
            DAMAGE_TO_OBJECTIVES,
            HEALING,
            ALLY_HEALING,
            ALLY_SHIELDING,
            CC_TIME_SECONDS,
            VISION_SCORE,
            WARDS_PLACED,
            WARDS_KILLED,
            CONTROL_WARDS_BOUGHT,
            DOUBLE_KILLS,
            TRIPLE_KILLS,
            QUADRA_KILLS,
            PENTA_KILLS,
            LARGEST_KILLING_SPREE,
            SOLO_KILLS,
            FIRST_BLOOD_KILL,
            FIRST_BLOOD_ASSIST,
            FIRST_TOWER_KILL,
            FIRST_TOWER_ASSIST,
            TURRET_KILLS,
            TURRET_PLATES,
            OBJECTIVES_STOLEN,
            KILL_PARTICIPATION,
            MAX_CS_ADVANTAGE,
            TIME_DEAD_SECONDS,
            ITEMS,
            TRINKET,
            KEYSTONE,
            PRIMARY_RUNE_TREE,
            SECONDARY_RUNE_TREE,
            SUMMONER_SPELLS);

    private PlayerGameStats() {}
  }

  /** {@code picks_bans}. */
  static final class PicksBans {
    static final Column<String> GAME_ID = varchar("game_id");
    static final Column<Integer> DRAFT_ORDER = integer("draft_order");
    static final Column<String> ACTION = varchar("action");
    static final Column<Integer> DRAFT_PHASE = integer("draft_phase");
    static final Column<Integer> TEAM_ID = integer("team_id");
    static final Column<String> SIDE = varchar("side");
    static final Column<Integer> CHAMPION_ID = integer("champion_id", true);
    static final Column<String> CHAMPION = varchar("champion", true);
    static final Column<String> ROLE = varchar("role", true);
    static final Column<Integer> PLAYER_ID = integer("player_id", true);

    static final Table TABLE =
        new Table(
            "picks_bans",
            GAME_ID,
            DRAFT_ORDER,
            ACTION,
            DRAFT_PHASE,
            TEAM_ID,
            SIDE,
            CHAMPION_ID,
            CHAMPION,
            ROLE,
            PLAYER_ID);

    private PicksBans() {}
  }

  /** {@code game_events}. */
  static final class GameEvents {
    static final Column<String> GAME_ID = varchar("game_id");
    static final Column<Integer> GAME_TIME_SECONDS = integer("game_time_seconds");
    static final Column<String> EVENT_TYPE = varchar("event_type");
    static final Column<String> SUBTYPE = varchar("subtype", true);
    static final Column<Integer> TEAM_ID = integer("team_id");
    static final Column<Integer> PLAYER_ID = integer("player_id", true);
    static final Column<Integer> VICTIM_PLAYER_ID = integer("victim_player_id", true);
    static final Column<List<Integer>> ASSISTING_PLAYER_IDS = integerList("assisting_player_ids");
    static final Column<String> LANE = varchar("lane", true);
    static final Column<Boolean> FIRST_BLOOD = bool("first_blood");
    static final Column<Integer> BOUNTY_GOLD = integer("bounty_gold", true);
    static final Column<Integer> SHUTDOWN_GOLD = integer("shutdown_gold", true);
    static final Column<Integer> POSITION_X = integer("position_x", true);
    static final Column<Integer> POSITION_Y = integer("position_y", true);

    static final Table TABLE =
        new Table(
            "game_events",
            GAME_ID,
            GAME_TIME_SECONDS,
            EVENT_TYPE,
            SUBTYPE,
            TEAM_ID,
            PLAYER_ID,
            VICTIM_PLAYER_ID,
            ASSISTING_PLAYER_IDS,
            LANE,
            FIRST_BLOOD,
            BOUNTY_GOLD,
            SHUTDOWN_GOLD,
            POSITION_X,
            POSITION_Y);

    private GameEvents() {}
  }

  /** {@code player_frames}. */
  static final class PlayerFrames {
    static final Column<String> GAME_ID = varchar("game_id");
    static final Column<Integer> PLAYER_ID = integer("player_id");
    static final Column<Integer> TEAM_ID = integer("team_id");
    static final Column<String> ROLE = varchar("role");
    static final Column<Integer> MINUTE = integer("minute");
    static final Column<Integer> TOTAL_GOLD = integer("total_gold");
    static final Column<Integer> CURRENT_GOLD = integer("current_gold");
    static final Column<Integer> XP = integer("xp");
    static final Column<Integer> LEVEL = integer("level");
    static final Column<Integer> CS = integer("cs");
    static final Column<Integer> JUNGLE_CS = integer("jungle_cs");
    static final Column<Integer> DAMAGE_TO_CHAMPIONS = integer("damage_to_champions");

    static final Table TABLE =
        new Table(
            "player_frames",
            GAME_ID,
            PLAYER_ID,
            TEAM_ID,
            ROLE,
            MINUTE,
            TOTAL_GOLD,
            CURRENT_GOLD,
            XP,
            LEVEL,
            CS,
            JUNGLE_CS,
            DAMAGE_TO_CHAMPIONS);

    private PlayerFrames() {}
  }

  /** {@code item_purchases}. */
  static final class ItemPurchases {
    static final Column<String> GAME_ID = varchar("game_id");
    static final Column<Integer> PLAYER_ID = integer("player_id");
    static final Column<Integer> TEAM_ID = integer("team_id");
    static final Column<Integer> GAME_TIME_SECONDS = integer("game_time_seconds");
    static final Column<Integer> ITEM_ID = integer("item_id");

    static final Table TABLE =
        new Table("item_purchases", GAME_ID, PLAYER_ID, TEAM_ID, GAME_TIME_SECONDS, ITEM_ID);

    private ItemPurchases() {}
  }

  /** Every table, in the order they are written. */
  static final List<Table> ALL =
      List.of(
          Teams.TABLE,
          Players.TABLE,
          Champions.TABLE,
          Items.TABLE,
          Games.TABLE,
          TeamGameStats.TABLE,
          PlayerGameStats.TABLE,
          PicksBans.TABLE,
          GameEvents.TABLE,
          PlayerFrames.TABLE,
          ItemPurchases.TABLE);
}
