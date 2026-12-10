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

/**
 * The query pipeline in the current process, over the fixture database: results, cuts, timeouts,
 * error messages and the schema. The worker process and the slots are in SafeQueryExecutorIT.
 */
class QueryEngineTest {

  private final List<ReadOnlyDatabase> opened = new ArrayList<>();

  @AfterEach
  void closeDatabases() throws Exception {
    for (ReadOnlyDatabase database : opened) {
      database.close();
    }
  }

  private QueryEngine executorWith(QueryProperties limits) {
    ReadOnlyDatabase database = new ReadOnlyDatabase(limits);
    opened.add(database);
    return QueryTestSupport.engine(database, limits);
  }

  private QueryEngine executor() {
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
        .extracting(column -> column.name())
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
        .extracting(column -> column.name())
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
  void keepsQuotedPortugueseColumnNames() {
    // The prompt asks the model for headers such as AS "Participação média".
    QueryResult result =
        executor()
            .run(
                "SELECT p.nickname AS \"Jogador\", round(avg(s.kill_participation), 2) AS"
                    + " \"Participação média\" FROM player_game_stats s JOIN players p ON"
                    + " p.id = s.player_id GROUP BY p.nickname ORDER BY 2 LIMIT 1");

    assertThat(result.columns())
        .extracting(c -> c.name())
        .containsExactly("Jogador", "Participação média");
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
  void runningOutOfDuckDbMemoryFailsTheQueryNotTheProcess() {
    QueryEngine executor = executor();

    // ~50 million rows aggregated into one ~300 MB string: tracked by DuckDB's memory_limit.
    assertThatThrownBy(() ->
            executor.run(
                "SELECT length(string_agg(a.role, ',')) AS n"
                    + " FROM player_frames a, player_frames b, player_frames c"))
        .isInstanceOfSatisfying(
            QueryFailedException.class,
            e -> {
              assertThat(e.kind()).isEqualTo(Kind.MEMORY);
              // RT-005: no "SET memory_limit" advice, no memory figures, no link.
              assertThat(e.detailForModel())
                  .isEqualTo(QueryEngine.MEMORY_DETAIL)
                  .doesNotContain("SET", "MiB", "http");
            });
    assertThat(executor.run("SELECT 42 AS ok").rows()).containsExactly(List.of(42));
  }

  /** 370^4 = 18.7 billion rows. */
  private static final String SLOW =
      "SELECT count(*) FROM player_frames a, player_frames b, player_frames c, player_frames d";

  @Test
  void slowQueriesAreStopped() {
    String sql = SLOW;
    QueryEngine executor =
        executorWith(
            limits(TestDatabase.fixture(), Duration.ofSeconds(1), 2, Duration.ofSeconds(2)));
    long start = System.nanoTime();

    assertThatThrownBy(() -> executor.run(sql)).isInstanceOf(QueryFailedException.class);
    assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(4));
  }

  @Test
  void aTimeoutTellsTheUserAndTheModel() {
    QueryEngine executor =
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
  void parallelQueriesGetTheirOwnResults() throws Exception {
    QueryEngine executor =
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
        QueryEngine.sanitize(
            "IO Error: Cannot open file \"%s\": denied\nLINE 1: SELECT * FROM (SELECT ..."
                .formatted(database));

    assertThat(detail).doesNotContain(database, "/tmp", "LINE").contains("<caminho>", "IO Error");
  }

  /**
   * DuckDB's max_expression_depth must never refuse what the validator accepts: the most deeply
   * nested query the validator lets through still runs, wrapper included.
   */
  @ParameterizedTest
  @ValueSource(strings = {"abs(%s)", "(SELECT %s)", "%s || 'x'", "CASE WHEN true THEN %s END"})
  void theDeepestQueryTheValidatorAcceptsStillRuns(String level) {
    QueryEngine executor = executor();
    String accepted = null;
    for (int depth = 1; depth < 200; depth++) {
      String expression = "1";
      for (int i = 0; i < depth; i++) {
        expression = level.formatted(expression);
      }
      String sql = "SELECT " + expression + " AS v";
      try {
        executor.run(sql);
        accepted = sql;
      } catch (QueryRejectedException e) {
        assertThat(e.detailForModel()).isEqualTo(SqlValidator.TOO_DEEP);
        break;
      }
    }
    assertThat(accepted).as("some depth is accepted").isNotNull();
    assertThat(executor.run(accepted).rows()).hasSize(1);
  }

  /**
   * After a fatal error DuckDB invalidates the instance and every later query fails: that is not
   * the query's fault, and the worker answering it is replaced.
   */
  @Test
  void anErrorThatLeavesTheDatabaseDeadIsUnavailable() {
    QueryProperties limits = limits();
    ReadOnlyDatabase database = org.mockito.Mockito.spy(new ReadOnlyDatabase(limits));
    opened.add(database);
    QueryEngine executor = QueryTestSupport.engine(database, limits);
    String failing = "SELECT CAST('abc' AS INTEGER) AS n";

    assertThatThrownBy(() -> executor.run(failing))
        .isInstanceOfSatisfying(
            QueryFailedException.class, e -> assertThat(e.kind()).isEqualTo(Kind.ERROR));

    org.mockito.Mockito.doReturn(false).when(database).alive();
    assertThatThrownBy(() -> executor.run(failing))
        .isInstanceOfSatisfying(
            QueryFailedException.class,
            e -> {
              assertThat(e.kind()).isEqualTo(Kind.UNAVAILABLE);
              assertThat(e.detailForModel()).doesNotContain("abc");
            });
  }

  /** RT-005: DuckDB's advice would lead the model to try SET statements and follow links. */
  @ParameterizedTest
  @ValueSource(
      strings = {
        "Out of Memory Error: failed to allocate data of size 64.0 MiB (81.1 MiB/122.0 MiB used)"
            + "\n\nPossible solutions:\n* Reducing the number of threads (SET threads=X)\n"
            + "* Increasing the memory limit (SET memory_limit='...GB')\n\n"
            + "See also https://duckdb.org/docs/current/guides/performance/how_to_tune_workloads",
        "Out of Range Error: Overflow in division of 1 / 0. Use TRY(...) to return NULL for this"
            + " expression, or SET error_on_division_by_zero=false to return NULL for all"
            + " divisions by zero.",
        "Invalid Input Error: More than one row returned by a subquery used as an expression -"
            + " scalar subqueries can only return a single row. Use \"SET"
            + " scalar_subquery_error_on_multiple_rows=false\" to revert to previous behavior.",
        "Parser Error: Max expression depth limit of 1000 exceeded. Use \"SET max_expression_depth"
            + " TO x\" to increase the maximum expression depth."
      })
  void modelDetailsDropSetAdviceLinksAndMemoryFigures(String message) {
    String detail = QueryEngine.sanitize(message);

    assertThat(detail).doesNotContain("SET", "http", "MiB used", "See also").isNotBlank();
    assertThat(detail).containsAnyOf("Error", "error");
  }

  @Test
  void modelDetailsKeepUrlsAndRelativePathsTheQueryWrote() {
    // RT-006: only absolute paths are hidden; text the query itself carried stays as written.
    assertThat(
            QueryEngine.sanitize(
                "Conversion Error: Could not convert string 'https://exemplo.com/a/b' to INT32"))
        .contains("'https://exemplo.com/a/b'");
    assertThat(QueryEngine.sanitize("Error: '../../etc/passwd' and /home/user/x.duckdb"))
        .contains("../../etc/passwd")
        .doesNotContain("/home/user");
  }

  @Test
  void theSchemaComesFromTheDatabaseWithItsComments() {
    DatabaseSchema schema = executor().schema();

    assertThat(schema.tables())
        .extracting(DatabaseSchema.Table::name)
        .contains("teams", "players", "games", "player_frames", "item_purchases")
        .hasSize(11);
    DatabaseSchema.Table games =
        schema.tables().stream().filter(t -> t.name().equals("games")).findFirst().orElseThrow();
    assertThat(games.comment()).isNotBlank();
    assertThat(games.columns())
        .extracting(DatabaseSchema.Column::name)
        .startsWith("id", "series_id");
    assertThat(games.columns()).allSatisfy(c -> assertThat(c.comment()).isNotBlank());
  }

  @Test
  void aMissingDatabaseIsReportedAsUnavailable() {
    QueryEngine executor =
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
    assertThatThrownBy(executor::schema)
        .isInstanceOfSatisfying(
            QueryFailedException.class, e -> assertThat(e.kind()).isEqualTo(Kind.UNAVAILABLE));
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

  /**
   * RT-015: a value the query builds can be quoted whole in DuckDB's message (here ~2 MB). What
   * goes to the LLM is short, on one line, and still says what went wrong.
   */
  @Test
  void anErrorQuotingAHugeValueReachesTheModelShort() {
    String sql =
        "WITH t AS (SELECT string_agg(a.game_id, '') AS s FROM player_frames a, player_frames b)"
            + " SELECT CAST(s AS INTEGER) FROM t";

    assertThatThrownBy(() -> executor().run(sql))
        .isInstanceOfSatisfying(
            QueryFailedException.class,
            e -> {
              assertThat(e.kind()).isEqualTo(Kind.ERROR);
              assertThat(e.detailForModel())
                  .hasSizeLessThanOrEqualTo(WorkerProtocol.MAX_DETAIL_CHARS + 1)
                  .contains("Could not convert string")
                  .contains("…'")
                  .doesNotContain("\n");
            });
  }

  @Test
  void longQuotedLiteralsAreCut() {
    String big = "x".repeat(10_000);
    assertThat(QueryEngine.shortenLiterals("a '" + big + "' b 'ok'", 5))
        .isEqualTo("a 'xxxxx…' b 'ok'");
    assertThat(QueryEngine.shortenLiterals("open '" + big, 3)).isEqualTo("open 'xxx…");
    assertThat(QueryEngine.sanitize("Conversion Error: '" + big + "'\n" + big))
        .hasSizeLessThanOrEqualTo(WorkerProtocol.MAX_DETAIL_CHARS + 1);
  }
}
