package com.cblolanalista.transform;

import java.nio.file.Path;
import java.util.List;
import java.util.Objects;
import org.springframework.boot.context.properties.ConfigurationProperties;

/** Where the raw snapshot is and where the database goes. Set in application-transform.yml. */
@ConfigurationProperties(prefix = "transform")
public record TransformProperties(
    Path rawDir, Path output, String league, List<Organization> organizations) {

  /**
   * Groups Leaguepedia team pages that are the same organization (e.g. Isurus Estral and Isurus).
   * Leaguepedia's Teams.OrganizationPage is empty for these teams, so the grouping is explicit.
   */
  public record Organization(String team, String organization) {}

  public TransformProperties {
    Objects.requireNonNull(rawDir, "transform.raw-dir");
    Objects.requireNonNull(output, "transform.output");
    Objects.requireNonNull(league, "transform.league");
    organizations = organizations == null ? List.of() : List.copyOf(organizations);
  }
}
