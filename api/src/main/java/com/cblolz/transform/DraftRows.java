package com.cblolz.transform;

import com.cblolz.transform.Tables.PicksBans;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;

/**
 * Rows for picks_bans from one Leaguepedia PicksAndBansS7 row. Team1 is the blue side. Each team's
 * bans and picks are listed in its own order (Team1Ban1..5, Team1Pick1..5, with Team1RoleN the role
 * of Team1PickN); the professional draft order interleaves them. Every pick must be the champion
 * that the team's player of that role actually played.
 */
final class DraftRows {

  /** A champion as played in the game, by side and role. */
  record Played(int playerId, int championId) {}

  private record Step(int team, String action, int index) {}

  /** The professional draft: 1-6 bans, 7-12 picks, 13-16 bans, 17-20 picks. */
  private static final List<Step> ORDER =
      List.of(
          new Step(1, "ban", 1),
          new Step(2, "ban", 1),
          new Step(1, "ban", 2),
          new Step(2, "ban", 2),
          new Step(1, "ban", 3),
          new Step(2, "ban", 3),
          new Step(1, "pick", 1),
          new Step(2, "pick", 1),
          new Step(2, "pick", 2),
          new Step(1, "pick", 2),
          new Step(1, "pick", 3),
          new Step(2, "pick", 3),
          new Step(2, "ban", 4),
          new Step(1, "ban", 4),
          new Step(2, "ban", 5),
          new Step(1, "ban", 5),
          new Step(2, "pick", 4),
          new Step(1, "pick", 4),
          new Step(1, "pick", 5),
          new Step(2, "pick", 5));

  private DraftRows() {}

  /**
   * @param draft the PicksAndBansS7 row of the game
   * @param teams Leaguepedia names of Team1 (blue) and Team2 (red) in the scoreboard
   * @param teamIds teams.id of blue and red
   * @param championId champion name (any spelling of the letters) to champions.id; throws if
   *     unknown
   * @param championName champions.id to champions.name
   * @param played "side/role" (side 1 or 2) to the champion played there
   */
  static List<Row> rows(
      String gameId,
      Map<String, String> draft,
      List<String> teams,
      List<Integer> teamIds,
      Function<String, Integer> championId,
      Function<Integer, String> championName,
      Map<String, Played> played) {
    for (int team = 1; team <= 2; team++) {
      if (!draft.get("Team" + team).equalsIgnoreCase(teams.get(team - 1))) {
        throw new IllegalStateException(
            "Draft has Team%d %s, the scoreboard has %s"
                .formatted(team, draft.get("Team" + team), teams.get(team - 1)));
      }
    }
    List<Row> rows = new ArrayList<>();
    for (int i = 0; i < ORDER.size(); i++) {
      Step step = ORDER.get(i);
      String prefix = "Team" + step.team();
      String name =
          draft.get(prefix + ("ban".equals(step.action()) ? "Ban" : "Pick") + step.index());
      Integer champion = champion(name, championId);
      String role = null;
      Integer player = null;
      if ("pick".equals(step.action())) {
        role = Transformer.role(draft.get(prefix + "Role" + step.index()));
        Played actual = played.get(step.team() + "/" + role);
        if (actual == null || !Objects.equals(actual.championId(), champion)) {
          throw new IllegalStateException(
              "Draft has %s picking %s for %s, but that is not what was played"
                  .formatted(draft.get(prefix), name, role));
        }
        player = actual.playerId();
      }
      Row row = PicksBans.TABLE.row();
      row.set(PicksBans.GAME_ID, gameId);
      row.set(PicksBans.DRAFT_ORDER, i + 1);
      row.set(PicksBans.ACTION, step.action());
      row.set(PicksBans.DRAFT_PHASE, i < 12 ? 1 : 2);
      row.set(PicksBans.TEAM_ID, teamIds.get(step.team() - 1));
      row.set(PicksBans.SIDE, step.team() == 1 ? "blue" : "red");
      row.set(PicksBans.CHAMPION_ID, champion);
      row.set(PicksBans.CHAMPION, champion == null ? null : championName.apply(champion));
      row.set(PicksBans.ROLE, role);
      row.set(PicksBans.PLAYER_ID, player);
      rows.add(row);
    }
    return rows;
  }

  /** A missed ban is "None" in Leaguepedia: no champion. An unknown name throws. */
  private static Integer champion(String name, Function<String, Integer> championId) {
    if (name == null || name.isBlank() || "None".equals(name)) {
      return null;
    }
    return championId.apply(name);
  }
}
