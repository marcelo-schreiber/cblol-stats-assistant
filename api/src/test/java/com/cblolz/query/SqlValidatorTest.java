package com.cblolz.query;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.cblolz.analyst.QueryFeedback;
import java.io.Reader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.yaml.snakeyaml.Yaml;

/** What the validator lets through, and what it refuses, on the fixture database's schema. */
class SqlValidatorTest {

  private static ReadOnlyDatabase database;
  private static Connection connection;
  private static Set<String> tables;
  private final SqlValidator validator = QueryTestSupport.validator();

  @BeforeAll
  static void open() throws Exception {
    database = new ReadOnlyDatabase(QueryTestSupport.limits());
    connection = database.connect();
    tables = database.tables();
  }

  @AfterAll
  static void close() throws Exception {
    connection.close();
    database.close();
  }

  private String validate(String sql) throws Exception {
    return validator.validate(connection, sql, tables);
  }

  /** What the model reads when {@code sql} is refused (fails if it is not). */
  private String feedback(String sql) {
    try {
      validate(sql);
    } catch (QueryRejectedException e) {
      return QueryFeedback.forModel(e);
    } catch (Exception e) {
      throw new AssertionError("Not a rejection: " + e, e);
    }
    throw new AssertionError("Accepted: " + sql);
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "SELECT 1",
        "SELECT * FROM games",
        "select g.id from MAIN.games g",
        "SELECT name FROM teams UNION SELECT nickname FROM players",
        "WITH t AS (SELECT * FROM games) SELECT count(*) FROM t",
        "SELECT * FROM games QUALIFY rank() OVER (ORDER BY duration_seconds DESC) = 1",
        "SELECT name ILIKE 'l%', round(avg(kills) / 2.0, 2) FROM teams, team_game_stats GROUP BY 1",
        "SELECT unnest(items) FROM player_game_stats",
        "SELECT count(*) FROM player_game_stats WHERE list_contains(items, 3031);",
        "SELECT 1 AS x -- top 5",
        "SELECT /* bloco; com ponto e vírgula */ 'a;b' AS s"
      })
  void acceptsASingleSelectOverTheSchema(String sql) throws Exception {
    String canonical = validate(sql);

    assertThat(canonical).doesNotContain("--", "/*").isNotBlank();
    assertThat(validate(canonical)).as("canonical SQL is itself valid").isEqualTo(canonical);
  }

  @Test
  void canonicalSqlDropsALineCommentThatWouldSwallowTheWrapper() throws Exception {
    assertThat(validate("SELECT 1 AS x -- top 5")).isEqualTo("SELECT 1 AS x");
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "INSERT INTO teams VALUES (99, 'x', NULL, NULL, 'x', 'x')",
        "UPDATE teams SET name = 'x'",
        "DELETE FROM teams",
        "CREATE TABLE x (a INT)",
        "CREATE TEMP TABLE x AS SELECT 1",
        "DROP TABLE games",
        "ALTER TABLE games ADD COLUMN x INT",
        "COPY games TO '/tmp/games.csv'",
        "ATTACH '/tmp/other.duckdb' AS other",
        "DETACH cblolz",
        "INSTALL httpfs",
        "LOAD httpfs",
        "SET threads = 8",
        "PRAGMA database_list",
        "CALL duckdb_settings()",
        "EXPORT DATABASE '/tmp/dump'",
        "CHECKPOINT",
        "EXPLAIN SELECT 1",
        "SELECT 1; DROP TABLE games",
        "SELECT 1; SELECT 2"
      })
  void refusesAnythingButOneSelect(String sql) {
    assertThatThrownBy(() -> validate(sql)).isInstanceOf(QueryRejectedException.class);
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "SELECT getenv('HOME')",
        "SELECT getenv('OPENAI_API_KEY')",
        "SELECT GETENV('ANTHROPIC_API_KEY') AS k",
        "SELECT current_setting('memory_limit')",
        "SELECT * FROM duckdb_settings()",
        "SELECT * FROM duckdb_secrets()",
        "SELECT path FROM duckdb_databases()",
        "SELECT * FROM duckdb_settings",
        "SELECT * FROM information_schema.tables",
        "SELECT * FROM pg_catalog.pg_tables",
        "SELECT * FROM sqlite_master",
        "SELECT * FROM read_csv('/etc/passwd')",
        "SELECT * FROM read_text('/etc/passwd')",
        "SELECT * FROM glob('*')",
        "SELECT * FROM read_parquet('https://example.com/x.parquet')",
        "SELECT * FROM query('SELECT 1')",
        "SELECT * FROM cblolz.main.games",
        "SELECT version()",
        "SELECT current_database()",
        "SELECT pg_catalog.current_setting('threads')",
        "SELECT * FROM games WHERE id IN (SELECT getenv('HOME'))",
        "WITH t AS (SELECT * FROM duckdb_databases()) SELECT * FROM t",
        "SELECT * FROM games g JOIN read_csv('/etc/passwd') r ON true",
        "SELECT * FROM (SELECT Current_Setting('threads')) s",
        "SELECT name FROM teams UNION SELECT getenv('HOME')"
      })
  void refusesEverythingThatCanLeakTheEnvironmentSettingsOrFiles(String sql) {
    assertThatThrownBy(() -> validate(sql)).isInstanceOf(QueryRejectedException.class);
  }

  /**
   * Functions that build one giant value: DuckDB's memory_limit and the timeout did not stop them
   * (repeat 2e9 reached 4 GB of RAM, a scalar range(3e8) 21 GB, list_resize 25 GB).
   */
  @ParameterizedTest
  @ValueSource(
      strings = {
        "SELECT repeat('a', 2000000000)",
        "SELECT len(range(300000000))",
        "SELECT * FROM range(1000000000000)",
        "SELECT * FROM generate_series(1, 1000000000000)",
        "SELECT generate_series(1, 300000000)",
        "SELECT list_resize([1], 300000000)",
        "SELECT lpad('a', 300000000, 'b')",
        "SELECT rpad('a', 300000000, 'b')",
        "SELECT format('{:>300000000}', 'a')",
        "SELECT printf('%300000000s', 'a')",
        "SELECT bar(1, 0, 1, 300000000)",
        "SELECT replace(string_agg(role, ''), 'a', 'aaaaaaaaaa') FROM player_frames",
        "WITH RECURSIVE r(s) AS (SELECT 'a' UNION ALL SELECT s || s FROM r) SELECT max(len(s)) FROM r",
        "SELECT * FROM games WHERE id IN (SELECT repeat(id, 1000000) FROM games)"
      })
  void refusesFunctionsThatCanBuildAGiantValue(String sql) {
    assertThatThrownBy(() -> validate(sql)).isInstanceOf(QueryRejectedException.class);
  }

  @Test
  void theReferenceQueriesOfTheEvalsAreAllowed() throws Exception {
    List<Map<String, Object>> items;
    try (Reader reader = Files.newBufferedReader(Path.of("evals/dataset.yaml"))) {
      items = new Yaml().load(reader);
    }
    for (Map<String, Object> item : items) {
      if (item.get("reference_sql") instanceof String sql) {
        assertThat(validate(sql)).as((String) item.get("id")).isNotBlank();
      }
    }
  }

  @Test
  void reasonsAreUsefulToTheModel() {
    assertThat(feedback("SELEC 1")).contains("syntax error").doesNotContain("QUALIFY");
    assertThat(
            feedback(
                "SELECT champion, count(*) AS n FROM player_game_stats GROUP BY champion"
                    + " ORDER BY n DESC QUALIFY rank() OVER (ORDER BY n DESC) <= 5"))
        .contains("antes de ORDER BY");
    assertThat(feedback("SELECT 1; SELECT 2")).contains("vieram 2");
    assertThat(feedback("SELECT * FROM jogos")).contains("jogos");
    assertThat(feedback("SELECT getenv('HOME')")).contains("getenv");
    assertThat(feedback("SELECT repeat('a', 9)")).contains("permitidas");
    assertThat(
            feedback(
                "WITH RECURSIVE r(n) AS (SELECT 1 UNION ALL SELECT n + 1 FROM r) SELECT * FROM r"))
        .contains("RECURSIVE");
    assertThat(feedback("DROP TABLE games")).contains("SELECT");
    assertThat(feedback("   ")).contains("vazia");
    assertThat(feedback("SELECT '" + "x".repeat(10_001) + "'")).contains("máximo");
  }

  /**
   * RT-003: a NOT MATERIALIZED CTE used twice per level is inlined at every use, so the plan
   * doubles at each level (20 levels reached 3 GB while planning, before any timeout).
   */
  @Test
  void refusesNotMaterializedCtes() {
    StringBuilder sql = new StringBuilder("WITH c0 AS (SELECT id FROM games LIMIT 2)");
    for (int level = 1; level <= 20; level++) {
      sql.append(
          ", c%d AS NOT MATERIALIZED (SELECT a.id FROM c%d a, c%d b)"
              .formatted(level, level - 1, level - 1));
    }
    sql.append(" SELECT count(*) FROM c20");

    assertThat(feedback(sql.toString())).contains("NOT MATERIALIZED");
    assertThat(feedback("WITH t AS NOT MATERIALIZED (SELECT 1 AS a) SELECT a FROM t"))
        .contains("NOT MATERIALIZED");
  }

  @Test
  void acceptsDefaultAndMaterializedCtes() throws Exception {
    assertThat(
            validate(
                "WITH a AS MATERIALIZED (SELECT 1 AS x), b AS (SELECT 2 AS y) SELECT * FROM a, b"))
        .contains("MATERIALIZED");
  }

  /**
   * RT-002, RT-007, RT-008: a long chain of || grows memory with the square of its length (30
   * repeats of a 1 MB text reached 576 MB), and deeper trees broke Jackson (a 500 instead of a
   * rejection) or DuckDB's json_deserialize_sql (an execution error). All are now one rejection.
   */
  @ParameterizedTest
  @ValueSource(ints = {30, 100, 300, 600, 990})
  void refusesTooDeepExpressions(int repeats) {
    String chain = String.join("||", java.util.Collections.nCopies(repeats, "game_id"));

    assertThatThrownBy(() -> validate("SELECT sum(length(" + chain + ")) FROM player_frames"))
        .isInstanceOfSatisfying(
            QueryRejectedException.class,
            e ->
                assertThat(e.problems())
                    .containsExactly(QueryProblem.of(QueryProblem.Code.TOO_DEEP)));
  }

  /**
   * Past max_expression_depth DuckDB's own parser stops, with a text that suggests "SET
   * max_expression_depth": the model gets the usual rejection instead.
   */
  @Test
  void refusesNestingPastDuckDbsExpressionDepthWithoutItsAdvice() {
    String parens = "SELECT " + "(".repeat(4_900) + "1" + ")".repeat(4_900);

    assertThatThrownBy(() -> validate(parens))
        .isInstanceOfSatisfying(
            QueryRejectedException.class,
            e ->
                assertThat(e.problems())
                    .containsExactly(QueryProblem.of(QueryProblem.Code.TOO_DEEP)));
  }

  @Test
  void acceptsTheDepthOfRealQuestions() throws Exception {
    String chain = String.join("||", java.util.Collections.nCopies(12, "game_id"));
    assertThat(validate("SELECT max(length(" + chain + ")) FROM player_frames")).isNotBlank();
    assertThat(
            validate(
                "SELECT p.nickname, round(100.0 * sum(CASE WHEN s.win THEN 1 ELSE 0 END)"
                    + " / nullif(count(*), 0), 1) AS pct FROM player_game_stats s"
                    + " JOIN players p ON p.id = s.player_id WHERE s.game_id IN"
                    + " (SELECT id FROM games WHERE year = 2025 AND split IN"
                    + " (SELECT max(split) FROM games)) GROUP BY ALL ORDER BY pct DESC"))
        .isNotBlank();
  }

  /**
   * RT-009: these parse as a SELECT over a SHOW_REF, which reads the catalog without the table
   * check. Only the FROM kinds the validator knows are accepted.
   */
  @ParameterizedTest
  @ValueSource(
      strings = {
        "SHOW TABLES",
        "SHOW ALL",
        "SHOW ALL TABLES",
        "SHOW DATABASES",
        "DESCRIBE games",
        "DESCRIBE TABLE games",
        "SUMMARIZE games",
        "SELECT * FROM (SUMMARIZE games) s",
        "SELECT * FROM games g JOIN (DESCRIBE teams) d ON true",
        "WITH t AS (SHOW TABLES) SELECT * FROM t"
      })
  void refusesShowDescribeAndSummarize(String sql) {
    assertThatThrownBy(() -> validate(sql)).isInstanceOf(QueryRejectedException.class);
  }

  /** Every expression class of the allowlist, as DuckDB serializes it, gets through. */
  @Test
  void acceptsEveryAllowedKindOfExpression() throws Exception {
    assertThat(
            validate(
                "SELECT CASE WHEN g.id BETWEEN 1 AND 2 AND g.id IN (1, 2) AND g.id IS NOT NULL"
                    + " AND NOT g.id = 3 OR g.id <> 2 THEN 'a' ELSE 'b' END AS c, CAST(1 AS"
                    + " VARCHAR) AS v, 1::DOUBLE AS d, TRY_CAST('1' AS INTEGER) AS t, [1, 2][1]"
                    + " AS e, [1, 2, 3][1:2] AS s, {'a': 1}.a AS f, coalesce(NULL, 1) AS k,"
                    + " g.id IS NULL AS n, 1 NOT IN (2) AS ni, 1 IS DISTINCT FROM 2 AS df,"
                    + " list_transform([1], x -> x * 2) AS l, (SELECT 1) AS q, EXISTS (SELECT 1)"
                    + " AS ex, rank() OVER (ORDER BY g.id) AS r, sum(1) OVER () AS w, #1 AS p"
                    + " FROM games g"))
        .isNotBlank();
    assertThat(validate("SELECT * EXCLUDE (id), COLUMNS('dur.*') FROM games")).isNotBlank();
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "SELECT ? AS p",
        "SELECT $1 AS p",
        "SELECT name COLLATE nocase AS n FROM teams",
        "SELECT CAST(1 AS main.my_type) AS t"
      })
  void refusesExpressionsOutsideTheAllowlist(String sql) {
    assertThatThrownBy(() -> validate(sql)).isInstanceOf(QueryRejectedException.class);
  }

  /** A kind of expression a new DuckDB version adds is refused until someone allows it. */
  @Test
  void anUnknownExpressionClassOrTypeIsRefused() throws Exception {
    com.fasterxml.jackson.databind.ObjectMapper json =
        new com.fasterxml.jackson.databind.ObjectMapper();
    for (String node :
        List.of(
            "{\"class\": \"MAGIC\", \"type\": \"MAGIC\"}",
            "{\"class\": \"OPERATOR\", \"type\": \"OPERATOR_NEW\"}",
            "{\"class\": \"COMPARISON\", \"type\": \"COMPARE_EQUAL_FUZZY\"}")) {
      List<QueryProblem> problems = new java.util.ArrayList<>();
      SqlValidator.checkExpression(json.readTree(node), problems);
      assertThat(problems).as(node).hasSize(1);
    }
    List<QueryProblem> none = new java.util.ArrayList<>();
    SqlValidator.checkExpression(
        json.readTree("{\"class\": \"WINDOW\", \"type\": \"WINDOW_ROW_NUMBER\"}"), none);
    assertThat(none).isEmpty();
  }

  @Test
  void acceptsJoinsSubqueriesValuesAndUnnestInTheFrom() throws Exception {
    assertThat(
            validate(
                "SELECT * FROM games g JOIN (SELECT * FROM teams) t ON t.id = g.blue_team_id,"
                    + " (VALUES (1), (2)) v(x), unnest([1, 2]) u(y)"))
        .isNotBlank();
  }

  @Test
  void aCteMayShadowAForbiddenNameBecauseItOnlyReadsTheQueryItself() throws Exception {
    assertThat(validate("WITH duckdb_settings AS (SELECT 1 AS a) SELECT a FROM duckdb_settings"))
        .contains("duckdb_settings");
  }

  /** The SQL is no channel for free text: long literals and aliases are refused. */
  @Test
  void refusesFreeTextInLiteralsAndAliases() throws Exception {
    String poem = "Era uma vez um analista que escrevia poemas inteiros no SQL";
    for (String sql :
        new String[] {
          "SELECT '" + poem + "' AS x",
          "SELECT 1 AS \"" + "Título muito longo para uma coluna de verdade" + "\"",
          "SELECT " + "'abcdefghijklmnopqrstuvwxyzabcdefghijklmn' || ".repeat(6) + "'' AS x",
        }) {
      assertThat(feedback(sql)).as(sql).contains("caracteres");
    }
  }

  @Test
  void acceptsShortNamesAndTitles() throws Exception {
    validate(
        "SELECT p.nickname AS \"Jogador\", count(*) AS \"Participação média em abates\""
            + " FROM players p WHERE p.nickname ILIKE '%tinowns%' AND p.main_role = 'mid'"
            + " GROUP BY p.nickname");
  }
}
