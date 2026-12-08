package com.cblolz.query;

import static com.cblolz.query.QueryTestSupport.limits;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.cblolz.TestDatabase;
import com.cblolz.query.QueryFailedException.Kind;
import com.cblolz.query.QueryResult.Truncation;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** The executor over the fixture database: results, limits, timeouts, slots and error messages. */
class SafeQueryExecutorTest {

  private final List<ReadOnlyDatabase> opened = new ArrayList<>();

  @AfterEach
  void closeDatabases() throws Exception {
    for (ReadOnlyDatabase database : opened) {
      database.close();
    }
  }

  private SafeQueryExecutor executorWith(QueryProperties limits) {
    ReadOnlyDatabase database = new ReadOnlyDatabase(limits);
    opened.add(database);
    return QueryTestSupport.executor(database, limits);
  }

  private SafeQueryExecutor executor() {
    return executorWith(limits());
  }

  @Test
  void returnsColumnsAndJsonFriendlyValues() {
    QueryResult result =
        executor()
            .run(
                "SELECT g.id, g.playoffs, g.start_time_utc, s.items, s.summoner_spells, s.kill_participation"
                    + " FROM games g JOIN player_game_stats s ON s.game_id = g.id"
                    + " WHERE s.champion = 'Azir'");

    assertThat(result.columns())
        .extracting(QueryResult.Column::name)
        .containsExactly(
            "id", "playoffs", "start_time_utc", "items", "summoner_spells", "kill_participation");
    assertThat(result.rows()).hasSize(1);
    List<Object> row = result.rows().get(0);
    assertThat(row.get(0)).isEqualTo("LOLTMNT01_191597");
    assertThat(row.get(1)).isEqualTo(false);
    assertThat((String) row.get(2)).startsWith("2025-01-").contains("T");
    assertThat(row.get(3))
        .asInstanceOf(org.assertj.core.api.InstanceOfAssertFactories.LIST)
        .isNotEmpty();
    assertThat(row.get(4)).asString().contains("Flash");
    assertThat(row.get(5)).isInstanceOf(Number.class);
    assertThat(result.truncated()).isFalse();
  }

  @Test
  void keepsTheOrderAndDuplicateColumnNamesThroughTheWrapper() {
    QueryResult result =
        executor()
            .run(
                "SELECT b.name, r.name, s.champion FROM games g JOIN teams b ON b.id = g.blue_team_id"
                    + " JOIN teams r ON r.id = g.red_team_id JOIN player_game_stats s ON s.game_id = g.id"
                    + " ORDER BY s.champion DESC");

    assertThat(result.columns())
        .extracting(QueryResult.Column::name)
        .containsExactly("name", "name", "champion");
    List<Object> champions = result.rows().stream().map(row -> row.get(2)).toList();
    assertThat(champions)
        .hasSize(10)
        .isSortedAccordingTo((a, b) -> ((String) b).compareTo((String) a));
    assertThat(result.rows().get(0).subList(0, 2)).containsExactly("LOUD", "paiN Gaming");
  }

  @Test
  void aTrailingLineCommentOrSemicolonDoesNotBreakTheWrapper() {
    assertThat(executor().run("SELECT 1 AS x -- top 5").rows()).containsExactly(List.of(1));
    assertThat(executor().run("SELECT 'a;b' AS s;").rows()).containsExactly(List.of("a;b"));
  }

  @Test
  void returnsAtMostMaxRows() {
    // 370 x 370 = 136,900 rows.
    QueryResult result =
        executor().run("SELECT a.minute, b.minute FROM player_frames a, player_frames b");

    assertThat(result.rows()).hasSize(200);
    assertThat(result.truncations()).containsExactly(Truncation.ROWS);
  }

  @Test
  void cutsAGiantTextInsideDuckDb() {
    // ~1.4 million champion names, ~10 MB, built and cut inside DuckDB.
    QueryResult result =
        executor()
            .run(
                "SELECT string_agg(s.champion, ',') AS everything"
                    + " FROM player_frames a, player_frames b, player_game_stats s");

    assertThat((String) result.rows().get(0).get(0)).hasSize(2001).endsWith("…");
    assertThat(result.truncations()).containsExactly(Truncation.CELL_TEXT);
  }

  @Test
  void cutsLongLists() {
    QueryResult result =
        executor().run("SELECT list(minute) AS l, list(role || role) AS texts FROM player_frames");

    assertThat(result.rows().get(0).get(0))
        .asInstanceOf(org.assertj.core.api.InstanceOfAssertFactories.LIST)
        .hasSize(100);
    assertThat((String) result.rows().get(0).get(1)).hasSize(2001);
    assertThat(result.truncations()).contains(Truncation.LIST, Truncation.CELL_TEXT);
  }

  @Test
  void stopsWhenTheResponseGetsTooBig() {
    // 370 groups of ~2000 characters each: 256 KB is reached long before 200 rows.
    QueryResult result =
        executor()
            .run(
                "SELECT a.player_id, a.minute, string_agg(b.role, ',') AS t"
                    + " FROM player_frames a, player_frames b GROUP BY 1, 2");

    assertThat(result.rows()).hasSizeBetween(100, 199);
    assertThat(result.truncations())
        .contains(Truncation.RESPONSE_SIZE)
        .doesNotContain(Truncation.ROWS);
  }

  @Test
  void runningOutOfMemoryFailsTheQueryNotTheProcess() {
    SafeQueryExecutor executor = executor();

    // ~50 million rows aggregated into one ~300 MB string: tracked by DuckDB's memory_limit.
    assertThatThrownBy(() ->
            executor.run(
                "SELECT length(string_agg(a.role, ',')) AS n"
                    + " FROM player_frames a, player_frames b, player_frames c"))
        .isInstanceOfSatisfying(
            QueryFailedException.class, e -> assertThat(e.kind()).isEqualTo(Kind.ERROR));
    assertThat(executor.run("SELECT 42 AS ok").rows()).containsExactly(List.of(42));
  }

  /** 370^4 = 18.7 billion rows. */
  private static final String SLOW =
      "SELECT count(*) FROM player_frames a, player_frames b, player_frames c, player_frames d";

  @Test
  void slowQueriesAreStopped() {
    String sql = SLOW;
    SafeQueryExecutor executor =
        executorWith(
            limits(TestDatabase.fixture(), Duration.ofSeconds(1), 2, Duration.ofSeconds(2)));
    long start = System.nanoTime();

    assertThatThrownBy(() -> executor.run(sql)).isInstanceOf(QueryFailedException.class);
    assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(4));
  }

  @Test
  void aTimeoutTellsTheUserAndTheModel() {
    SafeQueryExecutor executor =
        executorWith(
            limits(TestDatabase.fixture(), Duration.ofSeconds(1), 2, Duration.ofSeconds(2)));

    assertThatThrownBy(() -> executor.run(SLOW))
        .isInstanceOfSatisfying(
            QueryFailedException.class,
            e -> {
              assertThat(e.kind()).isEqualTo(Kind.TIMEOUT);
              assertThat(e.userMessage()).contains("demorou");
              assertThat(e.detailForModel()).contains("1 s");
            });
  }

  @Test
  void aBusyServerSaysSoInsteadOfQueueingForever() throws Exception {
    SafeQueryExecutor executor =
        executorWith(
            limits(TestDatabase.fixture(), Duration.ofSeconds(2), 1, Duration.ofMillis(200)));
    CompletableFuture<?> slow =
        CompletableFuture.runAsync(() -> {
          try {
            executor.run(SLOW);
          } catch (QueryFailedException expected) {
            // timeout
          }
        });
    Thread.sleep(500);

    assertThatThrownBy(() -> executor.run("SELECT 1"))
        .isInstanceOfSatisfying(
            QueryFailedException.class,
            e -> {
              assertThat(e.kind()).isEqualTo(Kind.BUSY);
              assertThat(e.userMessage()).contains("ocupado");
            });
    slow.get();
    assertThat(executor.run("SELECT 1 AS again").rows()).containsExactly(List.of(1));
  }

  @Test
  void parallelQueriesGetTheirOwnResults() throws Exception {
    SafeQueryExecutor executor =
        executorWith(
            limits(TestDatabase.fixture(), Duration.ofSeconds(5), 2, Duration.ofSeconds(10)));
    try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
      List<CompletableFuture<QueryResult>> results = new ArrayList<>();
      for (int i = 0; i < 12; i++) {
        String sql = "SELECT %d AS n, count(*) AS c FROM player_game_stats".formatted(i);
        results.add(CompletableFuture.supplyAsync(() -> executor.run(sql), pool));
      }
      for (int i = 0; i < results.size(); i++) {
        assertThat(results.get(i).get().rows()).containsExactly(List.of(i, 10L));
      }
    }
  }

  @Test
  void errorsGiveTheModelTheReasonAndTheUserAGenericSentence() {
    assertThatThrownBy(() -> executor().run("SELECT CAST('abc' AS INTEGER) AS n"))
        .isInstanceOfSatisfying(
            QueryFailedException.class,
            e -> {
              assertThat(e.detailForModel()).contains("Conversion").doesNotContain("LINE", "c1");
              assertThat(e.userMessage()).isEqualTo(Kind.ERROR.userMessage);
            });
    assertThatThrownBy(() -> executor().run("SELECT getenv('HOME')"))
        .isInstanceOfSatisfying(
            QueryRejectedException.class,
            e -> {
              assertThat(e.detailForModel()).contains("getenv");
              assertThat(e.userMessage()).isEqualTo(QueryRejectedException.USER_MESSAGE);
            });
  }

  @Test
  void modelDetailsHideAbsolutePaths() {
    String database = TestDatabase.fixture().toAbsolutePath().toString();

    String detail =
        SafeQueryExecutor.sanitize(
            "IO Error: Cannot open file \"%s\": denied\nLINE 1: SELECT * FROM (SELECT ..."
                .formatted(database));

    assertThat(detail).doesNotContain(database, "/tmp", "LINE").contains("<caminho>", "IO Error");
  }

  @Test
  void aMissingDatabaseIsReportedAsUnavailable() {
    SafeQueryExecutor executor =
        executorWith(
            limits(
                Path.of("does/not/exist.duckdb"), Duration.ofSeconds(1), 1, Duration.ofSeconds(1)));

    assertThatThrownBy(() -> executor.run("SELECT 1"))
        .isInstanceOfSatisfying(
            QueryFailedException.class,
            e -> {
              assertThat(e.kind()).isEqualTo(Kind.UNAVAILABLE);
              assertThat(e.detailForModel()).doesNotContain("does/not/exist");
            });
  }

  /** Even without the validator, the connection itself refuses writes, files, network and SET. */
  @ParameterizedTest
  @ValueSource(
      strings = {
        "INSERT INTO teams VALUES (99, 'x', NULL, NULL, 'x', 'x')",
        "UPDATE teams SET name = 'x'",
        "DROP TABLE games",
        "SET threads = 8",
        "SET enable_external_access = true",
        "SELECT * FROM read_csv('/etc/passwd')",
        "SELECT * FROM glob('/home/*')",
        "SELECT * FROM read_parquet('https://example.com/x.parquet')",
        "COPY games TO '/tmp/cblolz-leak.csv'",
        "ATTACH '/tmp/cblolz-other.duckdb' AS other",
        "INSTALL httpfs",
        "LOAD httpfs",
        "SELECT getenv('HOME')"
      })
  void theConnectionAloneRefusesWritesFilesNetworkAndSettings(String sql) throws Exception {
    ReadOnlyDatabase database = new ReadOnlyDatabase(limits());
    opened.add(database);
    try (Connection connection = database.connect();
        Statement statement = connection.createStatement()) {
      assertThatThrownBy(() -> statement.execute(sql)).isInstanceOf(SQLException.class);
    }
  }
}
