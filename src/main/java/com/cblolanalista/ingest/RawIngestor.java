package com.cblolanalista.ingest;

import static java.nio.charset.StandardCharsets.UTF_8;
import static java.nio.file.StandardCopyOption.ATOMIC_MOVE;
import static java.nio.file.StandardCopyOption.REPLACE_EXISTING;

import com.cblolanalista.ingest.IngestQueries.NamedQuery;
import com.cblolanalista.leaguepedia.LeaguepediaClient;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeSet;
import java.util.zip.GZIPOutputStream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Downloads a raw snapshot of the configured tournaments into {@code ingest.output-dir}:
 *
 * <pre>
 * cargo/&lt;table&gt;.json             rows of each Cargo query, as returned
 * games/&lt;id&gt;.json.gz             Riot match-v5 JSON per game   (id = LOLTMNT01_191597)
 * timelines/&lt;id&gt;.json.gz         Riot match-v5 timeline per game
 * ddragon/&lt;version&gt;/&lt;lang&gt;/*.json  Data Dragon files for every patch played
 * manifest.json                    counts, versions and anything missing
 * </pre>
 *
 * Every Leaguepedia response is cached by {@link LeaguepediaClient}, so an interrupted run can
 * simply be started again. The raw snapshot is the project's source of truth.
 */
public final class RawIngestor {

  private static final Logger log = LoggerFactory.getLogger(RawIngestor.class);
  private static final int PAGES_PER_WRITE = 10;

  private final LeaguepediaClient leaguepedia;
  private final DataDragonClient dataDragon;
  private final ObjectMapper json;
  private final IngestProperties properties;
  private final Clock clock;

  public RawIngestor(
      LeaguepediaClient leaguepedia,
      DataDragonClient dataDragon,
      ObjectMapper json,
      IngestProperties properties,
      Clock clock) {
    this.leaguepedia = leaguepedia;
    this.dataDragon = dataDragon;
    this.json = json;
    this.properties = properties;
    this.clock = clock;
  }

  /** Report of one run; also written as manifest.json. */
  public record Report(
      String fetchedAt,
      List<String> tournaments,
      Map<String, Integer> cargoRows,
      int games,
      int timelines,
      List<String> missingPages,
      List<String> ddragonVersions,
      List<String> unmatchedGameVersions) {}

  public Report run() {
    Path out = properties.outputDir();
    log.info("Ingesting {} into {}", properties.tournaments(), out.toAbsolutePath());

    Map<String, List<Map<String, String>>> cargo = new LinkedHashMap<>();
    for (NamedQuery query : IngestQueries.forTournaments(properties.tournaments())) {
      cargo.put(query.name(), fetchCargo(query));
    }
    TreeSet<String> teamPages = new TreeSet<>();
    for (Map<String, String> game : cargo.get("scoreboard_games")) {
      Optional.ofNullable(game.get("Team1")).ifPresent(teamPages::add);
      Optional.ofNullable(game.get("Team2")).ifPresent(teamPages::add);
    }
    TreeSet<String> playerLinks = new TreeSet<>();
    for (Map<String, String> player : cargo.get("scoreboard_players")) {
      Optional.ofNullable(player.get("Link")).ifPresent(playerLinks::add);
    }
    cargo.put(
        "teams", teamPages.isEmpty() ? List.of() : fetchCargo(IngestQueries.teams(teamPages)));
    cargo.put(
        "players",
        playerLinks.isEmpty() ? List.of() : fetchCargo(IngestQueries.players(playerLinks)));

    List<String> missing = new ArrayList<>();
    TreeSet<String> gameVersions = new TreeSet<>();
    Map<String, String> statsPages = new LinkedHashMap<>();
    Map<String, String> timelinePages = new LinkedHashMap<>();
    for (Map<String, String> row : cargo.get("postgame_metadata")) {
      String stats = row.get("StatsPage");
      if (stats == null || stats.isBlank()) {
        missing.add("StatsPage for " + row.get("GameId"));
        continue;
      }
      String id = fileId(stats);
      statsPages.put(stats, id);
      String timeline = row.get("TimelinePage");
      if (timeline == null || timeline.isBlank()) {
        missing.add("TimelinePage for " + row.get("GameId"));
      } else {
        timelinePages.put(timeline, id);
      }
    }
    int games =
        downloadPages(
            "games",
            statsPages,
            out.resolve("games"),
            missing,
            content -> gameVersion(content).ifPresent(gameVersions::add));
    int timelines =
        downloadPages("timelines", timelinePages, out.resolve("timelines"), missing, c -> {});

    List<String> unmatched = new ArrayList<>();
    List<String> ddragonVersions = downloadDataDragon(gameVersions, unmatched);

    Map<String, Integer> counts = new LinkedHashMap<>();
    cargo.forEach((name, rows) -> counts.put(name, rows.size()));
    Report report =
        new Report(
            clock.instant().toString(),
            properties.tournaments(),
            counts,
            games,
            timelines,
            missing,
            ddragonVersions,
            unmatched);
    writeText(out.resolve("manifest.json"), pretty(report));
    log.info(
        "Done: {} games, {} timelines, cargo rows {}, Data Dragon {}, missing {}",
        games,
        timelines,
        counts,
        ddragonVersions,
        missing.size());
    return report;
  }

  private List<Map<String, String>> fetchCargo(NamedQuery query) {
    List<Map<String, String>> rows = leaguepedia.cargoQuery(query.query());
    writeText(
        properties.outputDir().resolve("cargo").resolve(query.name() + ".json"), pretty(rows));
    log.info("Cargo {}: {} rows", query.name(), rows.size());
    return rows;
  }

  private interface ContentHook {
    void accept(String content);
  }

  private int downloadPages(
      String label,
      Map<String, String> titleToId,
      Path dir,
      List<String> missing,
      ContentHook hook) {
    List<String> titles = new ArrayList<>(titleToId.keySet());
    int written = 0;
    for (int i = 0; i < titles.size(); i += PAGES_PER_WRITE) {
      List<String> chunk = titles.subList(i, Math.min(i + PAGES_PER_WRITE, titles.size()));
      Map<String, String> contents = leaguepedia.fetchPages(chunk);
      for (String title : chunk) {
        String content = contents.get(title);
        if (content == null) {
          missing.add(title);
          continue;
        }
        writeGzip(dir.resolve(titleToId.get(title) + ".json.gz"), content);
        hook.accept(content);
        written++;
      }
      log.info("{}: {}/{}", label, Math.min(i + PAGES_PER_WRITE, titles.size()), titles.size());
    }
    return written;
  }

  private List<String> downloadDataDragon(TreeSet<String> gameVersions, List<String> unmatched) {
    if (gameVersions.isEmpty()) {
      return List.of();
    }
    List<String> available = dataDragon.versions();
    writeText(
        properties.outputDir().resolve("ddragon").resolve("versions.json"), pretty(available));
    TreeSet<String> selected = new TreeSet<>();
    for (String gameVersion : gameVersions) {
      String[] parts = gameVersion.split("\\.");
      String prefix = parts.length >= 2 ? parts[0] + "." + parts[1] + "." : gameVersion;
      available.stream()
          .filter(v -> v.startsWith(prefix))
          .findFirst()
          .ifPresentOrElse(selected::add, () -> unmatched.add(gameVersion));
    }
    for (String version : selected) {
      for (String language : properties.ddragonLanguages()) {
        for (String file : properties.ddragonFiles()) {
          Path target =
              properties
                  .outputDir()
                  .resolve("ddragon")
                  .resolve(version)
                  .resolve(language)
                  .resolve(file);
          if (!Files.isRegularFile(target)) {
            writeText(target, dataDragon.dataFile(version, language, file));
          }
        }
      }
      log.info("Data Dragon {}: done", version);
    }
    return List.copyOf(selected);
  }

  private Optional<String> gameVersion(String matchJson) {
    try {
      JsonNode version = json.readTree(matchJson).path("gameVersion");
      return version.isTextual() ? Optional.of(version.asText()) : Optional.empty();
    } catch (IOException e) {
      log.warn("Match JSON is not valid JSON: {}", e.toString());
      return Optional.empty();
    }
  }

  /** "V5 data:LOLTMNT01 191597" becomes "LOLTMNT01_191597". */
  public static String fileId(String statsPage) {
    String name = statsPage.substring(statsPage.indexOf(':') + 1).strip();
    return name.replaceAll("[^A-Za-z0-9._-]+", "_");
  }

  private String pretty(Object value) {
    try {
      return json.writerWithDefaultPrettyPrinter().writeValueAsString(value) + "\n";
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  private static void writeText(Path target, String content) {
    write(target, out -> out.write(content.getBytes(UTF_8)));
  }

  private static void writeGzip(Path target, String content) {
    write(
        target,
        out -> {
          try (OutputStream gzip = new GZIPOutputStream(out)) {
            gzip.write(content.getBytes(UTF_8));
          }
        });
  }

  private interface Writer {
    void write(OutputStream out) throws IOException;
  }

  /** Writes to a temp file and moves it into place, so an interrupted run leaves no half file. */
  private static void write(Path target, Writer writer) {
    try {
      Files.createDirectories(target.getParent());
      Path tmp = Files.createTempFile(target.getParent(), target.getFileName().toString(), ".tmp");
      try (OutputStream out = Files.newOutputStream(tmp)) {
        writer.write(out);
      }
      Files.move(tmp, target, REPLACE_EXISTING, ATOMIC_MOVE);
    } catch (IOException e) {
      throw new UncheckedIOException("Could not write " + target, e);
    }
  }
}
