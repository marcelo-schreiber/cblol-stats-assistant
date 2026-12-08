package com.cblolanalista.ingest;

import java.net.URI;
import java.nio.file.Path;
import java.util.List;
import java.util.Objects;
import org.springframework.boot.context.properties.ConfigurationProperties;

/** What to snapshot and where. Set in application-ingest.yml. */
@ConfigurationProperties(prefix = "ingest")
public record IngestProperties(
    Path outputDir,
    List<String> tournaments,
    URI ddragonUrl,
    List<String> ddragonLanguages,
    List<String> ddragonFiles) {

  public IngestProperties {
    Objects.requireNonNull(outputDir, "ingest.output-dir");
    Objects.requireNonNull(ddragonUrl, "ingest.ddragon-url");
    if (tournaments == null || tournaments.isEmpty()) {
      throw new IllegalArgumentException("ingest.tournaments must list at least one OverviewPage");
    }
    tournaments = List.copyOf(tournaments);
    ddragonLanguages = ddragonLanguages == null ? List.of() : List.copyOf(ddragonLanguages);
    ddragonFiles = ddragonFiles == null ? List.of() : List.copyOf(ddragonFiles);
  }
}
