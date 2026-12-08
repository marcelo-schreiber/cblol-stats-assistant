package com.cblolanalista.ingest;

import static java.util.stream.Collectors.joining;

import com.cblolanalista.leaguepedia.CargoQuery;
import java.util.Collection;
import java.util.List;
import java.util.stream.IntStream;
import java.util.stream.Stream;

/**
 * The Cargo queries that make up a raw snapshot. Field names were checked against {@code
 * action=cargofields}. Aliases avoid underscores, which Cargo turns into spaces in the output, and
 * list fields use {@code __full} to come back whole.
 */
final class IngestQueries {

  record NamedQuery(String name, CargoQuery query) {}

  private IngestQueries() {}

  /** Queries that only depend on the tournaments (OverviewPage values). */
  static List<NamedQuery> forTournaments(Collection<String> overviewPages) {
    return List.of(
        new NamedQuery(
            "tournaments",
            CargoQuery.from(
                    "Tournaments=T",
                    "T.Name, T.OverviewPage, T.DateStart, T.Date, T.League, T.Region, T.Split,"
                        + " T.SplitNumber, T.IsPlayoffs, T.TournamentLevel, T.Year")
                .withWhere(in("T.OverviewPage", overviewPages))
                .withOrderBy("T.OverviewPage")),
        new NamedQuery(
            "scoreboard_games",
            CargoQuery.from(
                    "ScoreboardGames=SG",
                    "SG.GameId, SG.MatchId, SG.OverviewPage, SG.Tournament,"
                        + " SG.N_GameInMatch=NGameInMatch, SG.DateTime_UTC=DateTimeUTC,"
                        + " SG.Team1, SG.Team2, SG.WinTeam, SG.LossTeam, SG.Winner,"
                        + " SG.Team1Score, SG.Team2Score, SG.Gamelength,"
                        + " SG.Gamelength_Number=GamelengthMinutes, SG.Patch,"
                        + " SG.Team1Kills, SG.Team2Kills, SG.Team1Gold, SG.Team2Gold,"
                        + " SG.Team1Towers, SG.Team2Towers, SG.Team1Inhibitors, SG.Team2Inhibitors,"
                        + " SG.Team1Dragons, SG.Team2Dragons, SG.Team1Elders, SG.Team2Elders,"
                        + " SG.Team1Barons, SG.Team2Barons, SG.Team1RiftHeralds, SG.Team2RiftHeralds,"
                        + " SG.Team1VoidGrubs, SG.Team2VoidGrubs, SG.Team1Atakhans, SG.Team2Atakhans,"
                        + " SG.Team1Picks__full=Team1Picks, SG.Team2Picks__full=Team2Picks,"
                        + " SG.Team1Bans__full=Team1Bans, SG.Team2Bans__full=Team2Bans,"
                        + " SG.RiotPlatformGameId")
                .withWhere(in("SG.OverviewPage", overviewPages))
                .withOrderBy("SG.GameId")),
        new NamedQuery(
            "scoreboard_players",
            CargoQuery.from(
                    "ScoreboardPlayers=SP",
                    "SP.GameId, SP.MatchId, SP.OverviewPage, SP.DateTime_UTC=DateTimeUTC,"
                        + " SP.Name, SP.Link, SP.Team, SP.TeamVs, SP.Side, SP.Role,"
                        + " SP.Role_Number=RoleNumber, SP.IngameRole, SP.Champion,"
                        + " SP.Kills, SP.Deaths, SP.Assists, SP.Gold, SP.CS,"
                        + " SP.DamageToChampions, SP.VisionScore, SP.TeamKills, SP.TeamGold,"
                        + " SP.PlayerWin, SP.SummonerSpells__full=SummonerSpells,"
                        + " SP.KeystoneRune, SP.Pentakills")
                .withWhere(in("SP.OverviewPage", overviewPages))
                .withOrderBy("SP.GameId, SP.Side, SP.Role_Number")),
        new NamedQuery(
            "picks_and_bans",
            CargoQuery.from("PicksAndBansS7=PB", draftFields())
                .withWhere(in("PB.OverviewPage", overviewPages))
                .withOrderBy("PB.GameId")),
        new NamedQuery(
            "match_schedule",
            CargoQuery.from(
                    "MatchSchedule=MS",
                    "MS.MatchId, MS.OverviewPage, MS.DateTime_UTC=DateTimeUTC, MS.Team1,"
                        + " MS.Team2, MS.Winner, MS.Team1Score, MS.Team2Score, MS.BestOf,"
                        + " MS.Round, MS.Phase, MS.Tab, MS.MatchDay, MS.IsTiebreaker, MS.FF,"
                        + " MS.MVP, MS.Patch, MS.ShownName")
                .withWhere(in("MS.OverviewPage", overviewPages))
                .withOrderBy("MS.MatchId")),
        new NamedQuery(
            "match_schedule_games",
            CargoQuery.from(
                    "MatchScheduleGame=MSG",
                    "MSG.GameId, MSG.MatchId, MSG.OverviewPage, MSG.N_GameInMatch=NGameInMatch,"
                        + " MSG.Blue, MSG.Red, MSG.Winner, MSG.MVP, MSG.IsRemake,"
                        + " MSG.IsChronobreak, MSG.FF, MSG.RiotPlatformGameId")
                .withWhere(in("MSG.OverviewPage", overviewPages))
                .withOrderBy("MSG.GameId")),
        new NamedQuery(
            "postgame_metadata",
            CargoQuery.from(
                    "PostgameJsonMetadata=PJ",
                    "PJ.GameId, PJ.MatchId, PJ.OverviewPage, PJ.N_GameInMatch=NGameInMatch,"
                        + " PJ.StatsPage, PJ.TimelinePage, PJ.RiotPlatformGameId")
                .withWhere(in("PJ.OverviewPage", overviewPages))
                .withOrderBy("PJ.GameId")));
  }

  /** Team infoboxes; scoreboard team names are team page names. */
  static NamedQuery teams(Collection<String> teamPages) {
    return new NamedQuery(
        "teams",
        CargoQuery.from(
                "Teams=T",
                "T.Name, T.OverviewPage, T.Short, T.Region, T.Location, T.IsDisbanded,"
                    + " T.RenamedTo")
            .withWhere(in("T.OverviewPage", teamPages))
            .withOrderBy("T.OverviewPage"));
  }

  /** Player infoboxes, resolved through PlayerRedirects because players rename. */
  static NamedQuery players(Collection<String> playerLinks) {
    return new NamedQuery(
        "players",
        CargoQuery.from(
                "PlayerRedirects=PR, Players=P",
                "PR.AllName, P.OverviewPage, P.ID, P.Name, P.NativeName, P.Country,"
                    + " P.NationalityPrimary, P.Birthdate, P.Role, P.Team, P.Residency")
            .withJoinOn("PR.OverviewPage=P.OverviewPage")
            .withWhere(in("PR.AllName", playerLinks))
            .withOrderBy("PR.AllName, P.OverviewPage"));
  }

  static String in(String column, Collection<String> values) {
    return column
        + " IN ("
        + values.stream().map(v -> "'" + v.replace("'", "''") + "'").collect(joining(", "))
        + ")";
  }

  private static String draftFields() {
    Stream<String> slots =
        Stream.of("Ban", "Pick", "Role")
            .flatMap(kind ->
                Stream.of("Team1", "Team2")
                    .flatMap(team -> IntStream.rangeClosed(1, 5).mapToObj(i -> team + kind + i)));
    return Stream.concat(
            Stream.of(
                "GameId",
                "MatchId",
                "OverviewPage",
                "N_GameInMatch=NGameInMatch",
                "Team1",
                "Team2",
                "Winner",
                "Team1PicksByRoleOrder",
                "Team2PicksByRoleOrder",
                "Phase",
                "IsComplete"),
            slots)
        .map(field -> "PB." + field)
        .collect(joining(", "));
  }
}
