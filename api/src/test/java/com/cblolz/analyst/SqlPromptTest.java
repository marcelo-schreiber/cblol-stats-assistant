package com.cblolz.analyst;

import static org.assertj.core.api.Assertions.assertThat;

import com.cblolz.TestDatabase;
import com.cblolz.query.DatabaseSchema;
import com.cblolz.query.QueryEngine;
import com.cblolz.query.QueryProperties;
import com.cblolz.query.ReadOnlyDatabase;
import com.cblolz.query.SqlValidator;
import java.io.Reader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.util.unit.DataSize;
import org.yaml.snakeyaml.Yaml;

/** The system prompt of the SQL calls, built from the real schema of the fixture database. */
class SqlPromptTest {

  private static DatabaseSchema schema;
  private static String prompt;
  private static ReadOnlyDatabase database;
  private static QueryEngine engine;

  @BeforeAll
  static void build() throws Exception {
    QueryProperties limits =
        new QueryProperties(
            TestDatabase.fixture(),
            200,
            2000,
            100,
            262_144,
            Duration.ofSeconds(5),
            "128MB",
            1,
            10_000,
            64,
            2,
            Duration.ofSeconds(2),
            new QueryProperties.Worker(
                DataSize.ofMegabytes(256),
                DataSize.ofMegabytes(64),
                Duration.ofSeconds(30),
                Duration.ofSeconds(2),
                false));
    database = new ReadOnlyDatabase(limits);
    engine = new QueryEngine(database, new SqlValidator(10_000, 64), limits);
    schema = engine.schema();
    prompt = new SqlPrompt(schema).sqlSystem();
  }

  @AfterAll
  static void close() throws Exception {
    database.close();
  }

  @Test
  void describesEveryTableAndColumnWithItsComment() {
    for (DatabaseSchema.Table table : schema.tables()) {
      assertThat(prompt).contains("## " + table.name() + " — " + table.comment());
      for (DatabaseSchema.Column column : table.columns()) {
        assertThat(prompt)
            .contains("- " + column.name() + " " + column.type() + ": " + column.comment());
      }
    }
    assertThat(schema.tables()).hasSize(11);
  }

  @Test
  void listsTheAllowedFunctionsButNotTheOperators() {
    String functions =
        prompt.substring(prompt.indexOf("Só estas funções: "), prompt.indexOf(". CASE, CAST"));

    assertThat(functions).contains("list_contains", "string_agg", "date_diff", "rank");
    assertThat(functions).doesNotContain("||", "~~", "getenv", "repeat(");
  }

  @Test
  void explainsTheJsonAndTheRefusal() {
    assertThat(prompt).contains("\"cannot_answer\"", "vendas de itens", "LTA South 2025", "unnest");
  }

  /**
   * "kaisa" has to find Kai'Sa: the name comparison the prompt teaches passes the validator and
   * ignores case, accents, apostrophes, spaces and dots (the fixture has only the champions of its
   * game).
   */
  @Test
  void theNameComparisonOfThePromptMatchesLooseSpellings() {
    String comparison = "regexp_replace(strip_accents(lower(c.name)), '[^a-z0-9]', '', 'g')";
    assertThat(prompt).contains(comparison + " LIKE '%kaisa%'");

    for (Map.Entry<String, String> entry :
        Map.of("kaisa", "Kai'Sa", "ksante", "K'Sante", "xinzhao", "Xin Zhao").entrySet()) {
      List<List<Object>> rows =
          engine
              .run(
                  "SELECT c.name FROM champions c WHERE %s LIKE '%%%s%%'"
                      .formatted(comparison, entry.getKey()))
              .rows();
      assertThat(rows).containsExactly(List.of(entry.getValue()));
    }
  }

  /** Quoting the eval dataset would let the model copy the answers and spoil the evals. */
  @Test
  void neverQuotesTheEvalDataset() throws Exception {
    List<Map<String, Object>> items;
    try (Reader reader = Files.newBufferedReader(Path.of("evals/dataset.yaml"))) {
      items = new Yaml().load(reader);
    }
    for (Map<String, Object> item : items) {
      assertThat(prompt).doesNotContain(((String) item.get("pergunta")).strip());
      if (item.get("sql_referencia") instanceof String sql) {
        assertThat(prompt).doesNotContain(sql.strip());
      }
    }
  }

  /**
   * About 3.5 characters per token in Portuguese: well below the 32K-token tier where Qwen3.7's
   * price goes up, with room for the conversation and corrections.
   */
  @Test
  void staysSmall() {
    assertThat(prompt.length()).isBetween(10_000, 45_000);
  }

  /** RT-015, again in the analyst: a long error detail never goes whole to the LLM. */
  @Test
  void theFailureSentBackToTheModelIsShortAndOnOneLine() {
    String prompt = SqlPrompt.sqlFailed("z".repeat(1_000_000) + "\nERROR forged");

    assertThat(prompt).hasSizeLessThan(SqlPrompt.MAX_FAILURE_DETAIL_CHARS + 200);
    assertThat(prompt.lines().count()).isEqualTo(2);
  }
}
