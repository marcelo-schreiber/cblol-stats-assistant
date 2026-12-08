package com.cblolanalista.ingest;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;

import com.cblolanalista.leaguepedia.FakeMediaWiki;
import com.cblolanalista.leaguepedia.FakeMediaWiki.Request;
import com.cblolanalista.leaguepedia.FakeMediaWiki.Response;
import com.cblolanalista.leaguepedia.LeaguepediaClient;
import com.cblolanalista.leaguepedia.TestSupport;
import com.cblolanalista.leaguepedia.TestSupport.FakeTime;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.GZIPInputStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class RawIngestorTest {

  private static final String SPLIT_1 = "LTA South/2025 Season/Split 1";
  private static final String MATCH = "{\"gameVersion\":\"15.2.652.6393\",\"participants\":[]}";

  @TempDir Path out;
  @TempDir Path cacheDir;

  private final ObjectMapper json = new ObjectMapper();
  private final List<String> ddragonPaths = new ArrayList<>();
  private HttpServer ddragon;

  @BeforeEach
  void startDataDragon() throws Exception {
    ddragon = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
    ddragon.createContext(
        "/",
        exchange -> {
          String path = exchange.getRequestURI().getPath();
          ddragonPaths.add(path);
          byte[] body =
              (path.equals("/api/versions.json") ? "[\"15.3.1\",\"15.2.1\",\"14.24.1\"]" : "{}")
                  .getBytes(UTF_8);
          exchange.sendResponseHeaders(200, body.length);
          try (OutputStream os = exchange.getResponseBody()) {
            os.write(body);
          }
        });
    ddragon.start();
  }

  @AfterEach
  void stopDataDragon() {
    ddragon.stop(0);
  }

  @Test
  void writesCargoTablesMatchJsonsTimelinesDataDragonAndManifest() throws Exception {
    try (FakeMediaWiki wiki = new FakeMediaWiki(RawIngestorTest::leaguepedia)) {
      RawIngestor.Report report = ingestor(wiki).run();

      assertThat(report.cargoRows())
          .containsEntry("tournaments", 1)
          .containsEntry("scoreboard_games", 2)
          .containsEntry("scoreboard_players", 2)
          .containsEntry("teams", 2)
          .containsEntry("players", 2)
          .containsEntry("postgame_metadata", 2);
      assertThat(report.games()).isEqualTo(1);
      assertThat(report.timelines()).isEqualTo(1);
      assertThat(report.missingPages())
          .containsExactlyInAnyOrder("V5 data:Gone 2", "V5 data:Gone 2/Timeline");
      assertThat(report.ddragonVersions()).containsExactly("15.2.1");

      JsonNode games = json.readTree(out.resolve("cargo/scoreboard_games.json").toFile());
      assertThat(games.get(0).path("GameId").asText()).isEqualTo("g1");
      assertThat(gunzip(out.resolve("games/LOLTMNT01_1.json.gz"))).isEqualTo(MATCH);
      assertThat(gunzip(out.resolve("timelines/LOLTMNT01_1.json.gz"))).isEqualTo("{\"frames\":[]}");
      assertThat(out.resolve("ddragon/15.2.1/pt_BR/champion.json")).exists();
      assertThat(ddragonPaths).contains("/cdn/15.2.1/data/en_US/champion.json");
      assertThat(json.readTree(out.resolve("manifest.json").toFile()).path("games").asInt())
          .isEqualTo(1);

      // Teams and players are looked up from what the scoreboards mention.
      assertThat(whereOf(wiki, "Teams=T")).contains("'LOUD'", "'paiN Gaming'");
      assertThat(whereOf(wiki, "PlayerRedirects=PR, Players=P")).contains("'Robo'", "'Wizer'");
    }
  }

  @Test
  void aSecondRunIsServedFromCacheAndSkipsExistingDataDragonFiles() throws Exception {
    try (FakeMediaWiki wiki = new FakeMediaWiki(RawIngestorTest::leaguepedia)) {
      ingestor(wiki).run();
      int wikiRequests = wiki.requests().size();
      int ddragonRequests = ddragonPaths.size();

      ingestor(wiki).run();

      // Only the missing page is asked for again; Data Dragon only re-reads the versions list.
      assertThat(wiki.requests().size() - wikiRequests).isEqualTo(2);
      assertThat(ddragonPaths.size() - ddragonRequests).isEqualTo(1);
    }
  }

  @Test
  void fileIdComesFromTheStatsPageName() {
    assertThat(RawIngestor.fileId("V5 data:LOLTMNT01 191597")).isEqualTo("LOLTMNT01_191597");
  }

  @Test
  void quotesInValuesAreEscapedInWhereClauses() {
    assertThat(IngestQueries.in("PR.AllName", List.of("D'Artagnan", "Robo")))
        .isEqualTo("PR.AllName IN ('D''Artagnan', 'Robo')");
  }

  private RawIngestor ingestor(FakeMediaWiki wiki) {
    LeaguepediaClient client =
        TestSupport.client(TestSupport.properties(wiki.apiUrl(), cacheDir, false), new FakeTime());
    DataDragonClient dataDragon =
        new DataDragonClient(
            HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build(),
            URI.create("http://127.0.0.1:" + ddragon.getAddress().getPort()),
            json);
    IngestProperties properties =
        new IngestProperties(
            out,
            List.of(SPLIT_1),
            URI.create("http://unused"),
            List.of("en_US", "pt_BR"),
            List.of("champion.json"));
    return new RawIngestor(
        client,
        dataDragon,
        json,
        properties,
        Clock.fixed(Instant.parse("2026-12-08T00:00:00Z"), ZoneOffset.UTC));
  }

  private static String whereOf(FakeMediaWiki wiki, String tables) {
    return wiki.requests().stream()
        .filter(r -> tables.equals(r.param("tables")))
        .map(r -> r.param("where"))
        .findFirst()
        .orElseThrow();
  }

  private static String gunzip(Path file) throws Exception {
    try (InputStream in = new GZIPInputStream(Files.newInputStream(file))) {
      return new String(in.readAllBytes(), UTF_8);
    }
  }

  private static Response leaguepedia(Request request) {
    if ("query".equals(request.param("action"))) {
      return pages(request.param("titles"));
    }
    if (!"0".equals(request.param("offset"))) {
      // Pages hold 2 rows in tests; every table here fits in the first page.
      return Response.json("{\"cargoquery\":[]}");
    }
    String rows =
        switch (request.param("tables")) {
          case "Tournaments=T" -> "{\"OverviewPage\":\"" + SPLIT_1 + "\"}";
          case "ScoreboardGames=SG" ->
              "{\"GameId\":\"g1\",\"Team1\":\"LOUD\",\"Team2\":\"paiN Gaming\"},"
                  + "{\"GameId\":\"g2\",\"Team1\":\"paiN Gaming\",\"Team2\":\"LOUD\"}";
          case "ScoreboardPlayers=SP" -> "{\"Link\":\"Robo\"},{\"Link\":\"Wizer\"}";
          case "Teams=T" -> "{\"OverviewPage\":\"LOUD\"},{\"OverviewPage\":\"paiN Gaming\"}";
          case "PlayerRedirects=PR, Players=P" -> "{\"AllName\":\"Robo\"},{\"AllName\":\"Wizer\"}";
          case "PostgameJsonMetadata=PJ" ->
              "{\"GameId\":\"g1\",\"StatsPage\":\"V5 data:LOLTMNT01 1\","
                  + "\"TimelinePage\":\"V5 data:LOLTMNT01 1/Timeline\"},"
                  + "{\"GameId\":\"g2\",\"StatsPage\":\"V5 data:Gone 2\","
                  + "\"TimelinePage\":\"V5 data:Gone 2/Timeline\"}";
          default -> "{\"GameId\":\"g1\"}";
        };
    String wrapped =
        rows.isEmpty()
            ? ""
            : String.join(
                ",",
                java.util.Arrays.stream(rows.split("(?<=\\}),(?=\\{)"))
                    .map(row -> "{\"title\":" + row + "}")
                    .toList());
    return Response.json("{\"cargoquery\":[" + wrapped + "]}");
  }

  private static Response pages(String titles) {
    StringBuilder pages = new StringBuilder();
    int id = 1;
    for (String title : titles.split("\\|")) {
      if (!pages.isEmpty()) {
        pages.append(',');
      }
      String content =
          title.equals("V5 data:LOLTMNT01 1")
              ? MATCH
              : title.equals("V5 data:LOLTMNT01 1/Timeline") ? "{\"frames\":[]}" : null;
      String quotedTitle = "\"" + title + "\"";
      if (content == null) {
        pages.append("\"-%d\":{\"title\":%s,\"missing\":\"\"}".formatted(id++, quotedTitle));
      } else {
        String escaped = content.replace("\\", "\\\\").replace("\"", "\\\"");
        pages.append(
            "\"%d\":{\"title\":%s,\"revisions\":[{\"slots\":{\"main\":{\"*\":\"%s\"}}}]}"
                .formatted(id++, quotedTitle, escaped));
      }
    }
    return Response.json("{\"query\":{\"pages\":{" + pages + "}}}");
  }
}
