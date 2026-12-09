package com.cblolz.transform;

import java.nio.file.Path;
import java.util.List;
import java.util.Objects;
import org.springframework.boot.context.properties.ConfigurationProperties;

/** Where the raw snapshot is and where the database goes. Set in application-transform.yml. */
@ConfigurationProperties(prefix = "transform")
public record TransformProperties(
    Path rawDir,
    Path output,
    String league,
    List<Organization> organizations,
    List<Stages> stages) {

  /**
   * Groups Leaguepedia team pages that are the same organization (e.g. Isurus Estral and Isurus).
   * Leaguepedia's Teams.OrganizationPage is empty for these teams, so the grouping is explicit.
   */
  public record Organization(String team, String organization) {}

  /**
   * The playoff tabs of a tournament page that is not a playoffs page. Leaguepedia's IsPlayoffs is
   * per page, and some pages hold the regular season and the playoffs together (LTA South 2025
   * Split 3). A page whose tabs are not all "Week N" or "Day N" must be listed here, even with no
   * playoff tabs (a group stage), so a new season never gets its playoffs marked as regular games.
   *
   * @param tournament the page, as Tournaments.OverviewPage (e.g. "LTA South/2025 Season/Split 3")
   * @param playoffTabs the MatchSchedule tabs that are playoffs (e.g. "Round 1", "Finals")
   */
  public record Stages(String tournament, List<String> playoffTabs) {
    public Stages {
      Objects.requireNonNull(tournament, "transform.stages[].tournament");
      playoffTabs = playoffTabs == null ? List.of() : List.copyOf(playoffTabs);
    }
  }

  public TransformProperties {
    Objects.requireNonNull(rawDir, "transform.raw-dir");
    Objects.requireNonNull(output, "transform.output");
    Objects.requireNonNull(league, "transform.league");
    organizations = organizations == null ? List.of() : List.copyOf(organizations);
    stages = stages == null ? List.of() : List.copyOf(stages);
  }
}
