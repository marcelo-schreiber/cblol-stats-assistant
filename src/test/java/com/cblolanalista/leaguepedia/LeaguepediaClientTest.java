package com.cblolanalista.leaguepedia;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.cblolanalista.leaguepedia.FakeMediaWiki.Request;
import com.cblolanalista.leaguepedia.FakeMediaWiki.Response;
import com.cblolanalista.leaguepedia.TestSupport.FakeTime;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class LeaguepediaClientTest {

  private static final CargoQuery GAMES =
      CargoQuery.from("ScoreboardGames=SG", "SG.GameId, SG.DateTime_UTC")
          .withWhere("SG.OverviewPage = 'LTA South/2025 Season/Split 2'")
          .withOrderBy("SG.GameId");

  @TempDir Path cacheDir;
  private final FakeTime time = new FakeTime();

  @Test
  void cargoQueryFollowsPagesUntilAShortPage() throws Exception {
    try (FakeMediaWiki wiki = new FakeMediaWiki(LeaguepediaClientTest::gamesByOffset)) {
      LeaguepediaClient client = client(wiki);

      List<Map<String, String>> rows = client.cargoQuery(GAMES);

      assertThat(rows).extracting(row -> row.get("GameId")).containsExactly("g1", "g2", "g3");
      assertThat(rows.get(0)).containsEntry("DateTime UTC", "2025-04-05 17:00:00");
      assertThat(wiki.requests()).extracting(r -> r.param("offset")).containsExactly("0", "2");
      Request first = wiki.requests().get(0);
      assertThat(first.param("action")).isEqualTo("cargoquery");
      assertThat(first.param("tables")).isEqualTo("ScoreboardGames=SG");
      assertThat(first.param("where"))
          .isEqualTo("SG.OverviewPage = 'LTA South/2025 Season/Split 2'");
      assertThat(first.param("order_by")).isEqualTo("SG.GameId");
      assertThat(first.param("limit")).isEqualTo("2");
    }
  }

  @Test
  void cargoQueryNeedsOrderByToPaginate() throws Exception {
    try (FakeMediaWiki wiki = new FakeMediaWiki(LeaguepediaClientTest::gamesByOffset)) {
      CargoQuery unordered = CargoQuery.from("ScoreboardGames=SG", "SG.GameId");

      assertThatThrownBy(() -> client(wiki).cargoQuery(unordered))
          .isInstanceOf(IllegalStateException.class)
          .hasMessageContaining("order_by");
    }
  }

  @Test
  void repeatedCargoQueryIsServedFromTheDiskCache() throws Exception {
    try (FakeMediaWiki wiki = new FakeMediaWiki(LeaguepediaClientTest::gamesByOffset)) {
      client(wiki).cargoQuery(GAMES);
      int requestsAfterFirstRun = wiki.requests().size();

      // A new client (as in a new run) sharing the cache directory.
      List<Map<String, String>> rows = client(wiki).cargoQuery(GAMES);

      assertThat(rows).hasSize(3);
      assertThat(wiki.requests()).hasSize(requestsAfterFirstRun);
    }
  }

  @Test
  void fetchPagesBatchesTitlesFollowsContinueAndSkipsMissingPages() throws Exception {
    try (FakeMediaWiki wiki = new FakeMediaWiki(LeaguepediaClientTest::pages)) {
      LeaguepediaClient client = client(wiki);

      Map<String, String> contents =
          client.fetchPages(List.of("V5_data:A", "V5 data:B", "V5 data:Missing"));

      // Requested spelling is kept even when the wiki normalizes the title.
      assertThat(contents)
          .containsExactly(
              Map.entry("V5_data:A", "{\"a\":1}"), Map.entry("V5 data:B", "{\"b\":2}"));
      assertThat(wiki.requests())
          .extracting(r -> r.param("titles"))
          .containsExactly("V5_data:A|V5 data:B", "V5_data:A|V5 data:B", "V5 data:Missing");
      assertThat(wiki.requests().get(1).param("rvcontinue")).isEqualTo("123|456");
    }
  }

  @Test
  void fetchPagesOnlyRequestsTitlesMissingFromTheCache() throws Exception {
    try (FakeMediaWiki wiki = new FakeMediaWiki(LeaguepediaClientTest::pages)) {
      client(wiki).fetchPages(List.of("V5_data:A", "V5 data:B"));
      wiki.requests().clear();

      Map<String, String> contents = client(wiki).fetchPages(List.of("V5_data:A", "V5 data:C"));

      assertThat(contents).containsKeys("V5_data:A", "V5 data:C");
      assertThat(wiki.requests()).extracting(r -> r.param("titles")).containsExactly("V5 data:C");
    }
  }

  private LeaguepediaClient client(FakeMediaWiki wiki) {
    return TestSupport.client(TestSupport.properties(wiki.apiUrl(), cacheDir, false), time);
  }

  private static Response gamesByOffset(Request request) {
    return switch (request.param("offset")) {
      case "0" ->
          Response.json(
              """
              {"cargoquery":[
                {"title":{"GameId":"g1","DateTime UTC":"2025-04-05 17:00:00"}},
                {"title":{"GameId":"g2","DateTime UTC":"2025-04-05 18:00:00"}}]}
              """);
      case "2" ->
          Response.json(
              """
              {"cargoquery":[{"title":{"GameId":"g3","DateTime UTC":null}}]}
              """);
      default -> Response.json("{\"cargoquery\":[]}");
    };
  }

  /** A first response cut short by the size cap (B comes back via rvcontinue). */
  private static Response pages(Request request) {
    String titles = request.param("titles");
    if ("V5_data:A|V5 data:B".equals(titles) && request.param("rvcontinue") == null) {
      return Response.json(
          """
          {"continue":{"rvcontinue":"123|456","continue":"||"},
           "query":{"normalized":[{"from":"V5_data:A","to":"V5 data:A"}],
            "pages":{
             "1":{"pageid":1,"title":"V5 data:A","revisions":[{"slots":{"main":{"*":"{\\"a\\":1}"}}}]},
             "2":{"pageid":2,"title":"V5 data:B"}}}}
          """);
    }
    if ("V5_data:A|V5 data:B".equals(titles)) {
      return Response.json(
          """
          {"query":{"normalized":[{"from":"V5_data:A","to":"V5 data:A"}],
            "pages":{
             "1":{"pageid":1,"title":"V5 data:A"},
             "2":{"pageid":2,"title":"V5 data:B","revisions":[{"slots":{"main":{"*":"{\\"b\\":2}"}}}]}}}}
          """);
    }
    if ("V5 data:C".equals(titles)) {
      return Response.json(
          """
          {"query":{"pages":{
            "3":{"pageid":3,"title":"V5 data:C","revisions":[{"slots":{"main":{"*":"{}"}}}]}}}}
          """);
    }
    return Response.json(
        """
        {"query":{"pages":{"-1":{"ns":0,"title":"V5 data:Missing","missing":""}}}}
        """);
  }
}
