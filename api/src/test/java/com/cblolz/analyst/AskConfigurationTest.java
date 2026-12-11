package com.cblolz.analyst;

import static org.assertj.core.api.Assertions.assertThat;

import com.cblolz.analyst.LlmProperties.Thinking;
import com.cblolz.query.DatabaseSchema;
import com.cblolz.query.QueryResult;
import com.cblolz.query.SqlExecutor;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** What the ask command prints. */
class AskConfigurationTest {

  private static final SqlExecutor ONE_ROW =
      new SqlExecutor() {
        @Override
        public QueryResult run(String sql) {
          return new QueryResult(
              List.of(new QueryResult.Column("n", "INTEGER")), List.of(List.of(1)), Set.of());
        }

        @Override
        public int maxRows() {

          return 50;
        }

        @Override
        public DatabaseSchema schema() {
          return new DatabaseSchema(List.of());
        }
      };

  private static String run(ScriptedLlm llm, String budget) throws Exception {
    Analyst analyst =
        new Analyst(
            llm,
            ONE_ROW,
            LlmTestSupport.properties("http://unused", "qwen3-7-flash", Thinking.OFF),
            new DailyBudget(new BigDecimal(budget), Clock.systemUTC()),
            new ObjectMapper());
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    AskConfiguration.run(
        analyst, new ObjectMapper(), "Teste?", new PrintStream(out, true, StandardCharsets.UTF_8));
    return out.toString(StandardCharsets.UTF_8);
  }

  @Test
  void printsTheAnswerAndASummary() throws Exception {
    String out = run(new ScriptedLlm().thenSql("SELECT 1 AS n").then("Um."), "0.11");

    assertThat(out)
        .contains("\"answer\" : \"Um.\"", "\"sql\" : \"SELECT 1 AS n\"", "\"assumptions\"")
        .contains("ASK_SUMMARY model=qwen3-7-flash thinking=false calls=2 sqlAttempts=1")
        .contains("costUsd=0.0004");
  }

  @Test
  void printsTheErrorWithItsKind() throws Exception {
    String out = run(new ScriptedLlm(), "0");

    assertThat(out).contains("\"error\" : \"BUDGET_EXCEEDED\"", "limite diário");
  }
}
