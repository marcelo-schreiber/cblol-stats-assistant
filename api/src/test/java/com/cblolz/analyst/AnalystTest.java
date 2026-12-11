package com.cblolz.analyst;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.cblolz.TestDatabase;
import com.cblolz.analyst.AnalystException.Kind;
import com.cblolz.analyst.LlmClient.Mode;
import com.cblolz.analyst.LlmClient.Role;
import com.cblolz.analyst.LlmProperties.Thinking;
import com.cblolz.query.DatabaseSchema;
import com.cblolz.query.QueryEngine;
import com.cblolz.query.QueryFailedException;
import com.cblolz.query.QueryProblem;
import com.cblolz.query.QueryProperties;
import com.cblolz.query.QueryResult;
import com.cblolz.query.QueryResult.Truncation;
import com.cblolz.query.ReadOnlyDatabase;
import com.cblolz.query.SqlExecutor;
import com.cblolz.query.SqlValidator;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.util.unit.DataSize;

/** The question loop with a scripted LLM and the real query engine over the fixture database. */
class AnalystTest {

  private static ReadOnlyDatabase database;
  private static QueryEngine engine;

  private final ObjectMapper json = new ObjectMapper();
  private final ScriptedLlm llm = new ScriptedLlm();
  private final AtomicLong now = new AtomicLong();
  private final List<Duration> sleeps = new ArrayList<>();

  @BeforeAll
  static void open() {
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
  }

  @AfterAll
  static void close() throws Exception {
    database.close();
  }

  private static LlmProperties properties() {
    return LlmTestSupport.properties("http://unused", "qwen3-7-flash", Thinking.OFF);
  }

  private Analyst analyst(SqlExecutor executor, LlmProperties properties, DailyBudget budget) {
    return new Analyst(llm, executor, properties, budget, json, now::get, sleeps::add);
  }

  private Analyst analyst() {
    return analyst(engine, properties(), budget("0.11"));
  }

  /** The engine, saying it returns at most {@code maxRows} rows (query.max-rows). */
  private static SqlExecutor rowsUpTo(int maxRows) {
    return new SqlExecutor() {
      @Override
      public QueryResult run(String sql) {
        return engine.run(sql);
      }

      @Override
      public DatabaseSchema schema() {
        return engine.schema();
      }

      @Override
      public int maxRows() {
        return maxRows;
      }
    };
  }

  private static DailyBudget budget(String limit) {
    return new DailyBudget(new BigDecimal(limit), Clock.systemUTC());
  }

  @Test
  void answersOnTheFirstTry() {
    llm.thenSql("SELECT count(*) AS games FROM games").then("A LTA South 2025 teve 1 jogo.");

    Answer answer = analyst().ask("Quantos jogos teve?");

    assertThat(answer.answer()).isEqualTo("A LTA South 2025 teve 1 jogo.");
    assertThat(answer.sql()).isEqualTo("SELECT count(*) AS games FROM games");
    assertThat(answer.assumptions()).containsExactly("Considerei todos os jogos.");
    assertThat(((Number) answer.data().rows().get(0).get(0)).longValue()).isOne();
    assertThat(llm.modes()).containsExactly(Mode.SQL, Mode.ANSWER);
    assertThat(answer.usage().llmCalls()).isEqualTo(2);
    assertThat(answer.usage().sqlAttempts()).isOne();
    assertThat(answer.usage().costUsd())
        .isEqualByComparingTo(ScriptedLlm.COST.multiply(BigDecimal.TWO));
    assertThat(answer.usage().promptTokens()).isEqualTo(18_000);
    assertThat(answer.usage().model()).isEqualTo("qwen3-7-flash");
    // The SQL call sees the schema; the answer call sees the question, the SQL and the rows.
    ScriptedLlm.Call sql = llm.calls().get(0);
    assertThat(sql.messages().get(0).role()).isEqualTo(Role.SYSTEM);
    assertThat(sql.messages().get(0).text()).contains("## games", "list_contains");
    assertThat(sql.lastUserText()).isEqualTo("Pergunta: Quantos jogos teve?");
    assertThat(llm.calls().get(1).lastUserText())
        .contains("Quantos jogos teve?", "SELECT count(*) AS games FROM games", "[[1]]", "games");
  }

  @Test
  void theUsageNamesTheModelsThatAnsweredNotTheConfiguredOne() {
    // The chain fell back to glm for the SQL call; the answer came from qwen3.7 again.
    llm.then(
            call -> {
              LlmReply sql =
                  ScriptedLlm.reply(
                      "{\"sql\": \"SELECT count(*) AS games FROM games\", \"assumptions\": [],"
                          + " \"cannot_answer\": null}");
              return new LlmReply(sql.content(), 10, 0, 5, 0, ScriptedLlm.COST, 1, "glm-4-7-flash");
            })
        .then("Teve 1 jogo.");

    Answer answer = analyst().ask("Quantos jogos teve?");

    assertThat(answer.usage().model()).isEqualTo("glm-4-7-flash,qwen3-7-flash");
  }

  @Test
  void sendsARejectionBackAndRunsTheCorrection() {
    llm.thenSql("SELECT getenv('HOME') AS h")
        .thenSql("SELECT count(*) AS teams FROM teams")
        .then("São 2 times.");

    Answer answer = analyst().ask("Quantos times?");

    assertThat(answer.sql()).isEqualTo("SELECT count(*) AS teams FROM teams");
    assertThat(answer.usage().sqlAttempts()).isEqualTo(2);
    assertThat(llm.modes()).containsExactly(Mode.SQL, Mode.SQL, Mode.ANSWER);
    ScriptedLlm.Call retry = llm.calls().get(1);
    assertThat(retry.lastUserText()).startsWith("A consulta falhou:").contains("getenv");
    // The correction keeps the conversation: its own previous reply comes before the failure.
    assertThat(retry.messages().get(retry.messages().size() - 2).text()).contains("getenv");
  }

  @Test
  void sendsAnExecutionErrorBackToo() {
    llm.thenSql("SELECT CAST('abc' AS INTEGER) AS n").thenSql("SELECT 1 AS n").then("Um.");

    assertThat(analyst().ask("Teste?").usage().sqlAttempts()).isEqualTo(2);
    assertThat(llm.calls().get(1).lastUserText()).contains("Conversion");
  }

  @Test
  void canSkipWritingTheAnswer() {
    llm.thenSql("SELECT 1 AS n");

    Answer answer = analyst().ask("Teste?", false);

    assertThat(answer.answer()).isNull();
    assertThat(answer.sql()).isEqualTo("SELECT 1 AS n");
    assertThat(answer.data().rows()).hasSize(1);
    assertThat(llm.modes()).containsExactly(Mode.SQL);
  }

  @Test
  void stopsAfterThreeFailedAttempts() {
    llm.thenSql("SELECT * FROM jogos").thenSql("SELECT * FROM jogos").thenSql("DROP TABLE games");

    assertThatThrownBy(() -> analyst().ask("Quantos jogos?"))
        .isInstanceOfSatisfying(
            AnalystException.class,
            e -> {
              assertThat(e.kind()).isEqualTo(Kind.NO_VALID_SQL);
              assertThat(e.userMessage()).contains("consulta válida");
              assertThat(e.getMessage()).contains("3 attempts");
            });
    assertThat(llm.modes()).containsExactly(Mode.SQL, Mode.SQL, Mode.SQL);
  }

  /**
   * RT-010: a query out of memory or time may have cost a new worker, and an injected prompt would
   * send it again: the question stops at the first one.
   */
  @ParameterizedTest
  @EnumSource(
      value = QueryFailedException.Kind.class,
      names = {"MEMORY", "TIMEOUT"})
  void stopsAtTheFirstQueryOutOfMemoryOrTime(QueryFailedException.Kind kind) {
    AtomicInteger runs = new AtomicInteger();
    SqlExecutor heavy =
        new SqlExecutor() {
          @Override
          public QueryResult run(String sql) {
            runs.incrementAndGet();
            throw new QueryFailedException(
                kind, QueryProblem.of(QueryProblem.Code.DUCKDB, "pesada"), null);
          }

          @Override
          public int maxRows() {

            return 50;
          }

          @Override
          public DatabaseSchema schema() {
            return engine.schema();
          }
        };
    llm.thenSql("SELECT 1").thenSql("SELECT 1");

    assertThatThrownBy(() -> analyst(heavy, properties(), budget("0.11")).ask("Bomba?"))
        .isInstanceOfSatisfying(
            AnalystException.class,
            e -> {
              assertThat(e.kind()).isEqualTo(Kind.NO_VALID_SQL);
              assertThat(e.heavyQueries()).isOne();
              assertThat(e.getMessage()).contains("1 attempts");
            });
    assertThat(runs).hasValue(1);
    assertThat(llm.modes()).containsExactly(Mode.SQL);
  }

  @Test
  void questionsTheDataCannotAnswerRunNoSql() {
    AtomicInteger runs = new AtomicInteger();
    SqlExecutor counting = counting(runs);
    llm.then(
        "{\"sql\": null, \"assumptions\": [], \"cannot_answer\":"
            + " \"O banco não tem as vendas de itens, só as compras.\"}");

    Answer answer = analyst(counting, properties(), budget("0.11")).ask("Quem vendeu mais itens?");

    assertThat(answer.answer()).contains("vendas");
    assertThat(answer.sql()).isNull();
    assertThat(answer.data()).isNull();
    assertThat(answer.usage().llmCalls()).isOne();
    assertThat(runs).hasValue(0);
  }

  @Test
  void aReplyThatIsNotJsonCountsAsAnAttempt() {
    llm.then("Claro! Vou montar a consulta.")
        .then(
            "```json\n{\"sql\": \"SELECT 2 AS n\", \"assumptions\": [], \"cannot_answer\": null}\n```")
        .then("Dois.");

    Answer answer = analyst().ask("Teste?");

    assertThat(answer.sql()).isEqualTo("SELECT 2 AS n");
    assertThat(answer.usage().sqlAttempts()).isEqualTo(2);
    assertThat(llm.calls().get(1).lastUserText()).contains("objeto JSON");
  }

  @Test
  void aBusyExecutorIsTriedAgainWithoutAskingTheLlm() {
    AtomicInteger runs = new AtomicInteger();
    SqlExecutor busyOnce =
        new SqlExecutor() {
          @Override
          public QueryResult run(String sql) {
            if (runs.incrementAndGet() == 1) {
              throw new QueryFailedException(
                  QueryFailedException.Kind.BUSY,
                  QueryProblem.of(QueryProblem.Code.DUCKDB, "ocupado"),
                  null);
            }
            return engine.run(sql);
          }

          @Override
          public int maxRows() {

            return 50;
          }

          @Override
          public DatabaseSchema schema() {
            return engine.schema();
          }
        };
    llm.thenSql("SELECT 1 AS n").then("Um.");

    Answer answer = analyst(busyOnce, properties(), budget("0.11")).ask("Teste?");

    assertThat(answer.answer()).isEqualTo("Um.");
    assertThat(runs).hasValue(2);
    assertThat(sleeps).containsExactly(Duration.ofSeconds(2));
    assertThat(llm.modes()).containsExactly(Mode.SQL, Mode.ANSWER);
  }

  @Test
  void aBusyExecutorTwiceTellsTheUserToTryAgain() {
    SqlExecutor busy =
        failing(
            new QueryFailedException(
                QueryFailedException.Kind.BUSY,
                QueryProblem.of(QueryProblem.Code.DUCKDB, "ocupado"),
                null));
    llm.thenSql("SELECT 1 AS n");

    assertThatThrownBy(() -> analyst(busy, properties(), budget("0.11")).ask("Teste?"))
        .isInstanceOfSatisfying(
            AnalystException.class, e -> assertThat(e.kind()).isEqualTo(Kind.BUSY));
    assertThat(llm.calls()).hasSize(1);
  }

  @Test
  void unavailableDataStopsTheQuestion() {
    SqlExecutor unavailable =
        failing(
            new QueryFailedException(
                QueryFailedException.Kind.UNAVAILABLE,
                QueryProblem.of(QueryProblem.Code.DUCKDB, "sem banco"),
                null));
    llm.thenSql("SELECT 1 AS n");

    assertThatThrownBy(() -> analyst(unavailable, properties(), budget("0.11")).ask("Teste?"))
        .isInstanceOfSatisfying(
            AnalystException.class, e -> assertThat(e.kind()).isEqualTo(Kind.DATA_UNAVAILABLE));
    assertThat(llm.calls()).hasSize(1);
  }

  @Test
  void anUnavailableSchemaStopsBeforeAnyCall() {
    SqlExecutor noSchema =
        new SqlExecutor() {
          @Override
          public QueryResult run(String sql) {
            throw new AssertionError("no query expected");
          }

          @Override
          public int maxRows() {

            return 50;
          }

          @Override
          public DatabaseSchema schema() {
            throw new QueryFailedException(
                QueryFailedException.Kind.UNAVAILABLE,
                QueryProblem.of(QueryProblem.Code.DUCKDB, "x"),
                null);
          }
        };

    assertThatThrownBy(() -> analyst(noSchema, properties(), budget("0.11")).ask("Teste?"))
        .isInstanceOfSatisfying(
            AnalystException.class, e -> assertThat(e.kind()).isEqualTo(Kind.DATA_UNAVAILABLE));
    assertThat(llm.calls()).isEmpty();
  }

  @Test
  void theDailyBudgetIsCheckedBeforeEveryCall() {
    // The free model: its worst case is zero, so only what was spent counts.
    LlmProperties free = LlmTestSupport.properties("http://unused", "glm-4-7-flash", Thinking.OFF);
    DailyBudget budget = budget("0.0003");
    llm.thenSql("SELECT 1 AS n").then("Um.");
    analyst(engine, free, budget).ask("Primeira?");

    // 0.0004 spent: over the limit, so the next question makes no call at all.
    assertThatThrownBy(() -> analyst(engine, free, budget).ask("Segunda?"))
        .isInstanceOfSatisfying(
            AnalystException.class,
            e -> {
              assertThat(e.kind()).isEqualTo(Kind.BUDGET_EXCEEDED);
              assertThat(e.userMessage()).contains("limite diário");
            });
    assertThat(llm.calls()).hasSize(2);
  }

  @Test
  void aCallWhoseWorstCaseDoesNotFitIsNotMade() {
    BigDecimal worst =
        properties()
            .worstCaseCostUsd(
                LlmClient.Message.chars(
                    List.of(
                        LlmClient.Message.system(new SqlPrompt(engine.schema()).sqlSystem()),
                        LlmClient.Message.user(SqlPrompt.question("Teste?")))),
                Mode.SQL);
    DailyBudget budget = budget(worst.subtract(new BigDecimal("0.00000001")).toPlainString());

    assertThatThrownBy(() -> analyst(engine, properties(), budget).ask("Teste?"))
        .isInstanceOfSatisfying(
            AnalystException.class, e -> assertThat(e.kind()).isEqualTo(Kind.BUDGET_EXCEEDED));
    assertThat(llm.calls()).isEmpty();
  }

  @Test
  void aCallThatMayHaveBeenBilledCountsAtItsWorstCase() {
    BigDecimal worst = new BigDecimal("0.0005");
    llm.then(call -> {
      throw new AnalystException(Kind.LLM_UNAVAILABLE, "read timed out").withCostUsd(worst);
    });
    DailyBudget budget = budget("0.11");

    assertThatThrownBy(() -> analyst(engine, properties(), budget).ask("Teste?"))
        .isInstanceOfSatisfying(
            AnalystException.class,
            e -> {
              assertThat(e.kind()).isEqualTo(Kind.LLM_UNAVAILABLE);
              assertThat(e.costUsd()).isEqualByComparingTo(worst);
            });
    assertThat(budget.spentToday()).isEqualByComparingTo(worst);
    assertThat(budget.reservedToday()).isZero();
  }

  @Test
  void theQuestionDeadlineCoversEveryCall() {
    llm.then(call -> {
      now.addAndGet(Duration.ofSeconds(61).toNanos());
      return ScriptedLlm.reply(
          "{\"sql\": \"SELECT 1 AS n\", \"assumptions\": [], \"cannot_answer\": null}");
    });

    assertThatThrownBy(() -> analyst().ask("Teste?"))
        .isInstanceOfSatisfying(
            AnalystException.class, e -> assertThat(e.kind()).isEqualTo(Kind.TIMEOUT));
    assertThat(llm.calls()).hasSize(1);
  }

  @Test
  void aCallStillRunningAtTheDeadlineIsAbandoned() {
    LlmProperties shortQuestion =
        LlmTestSupport.properties(
            "http://unused",
            "sk",
            "qwen3-7-flash",
            Thinking.OFF,
            Duration.ofSeconds(20),
            Duration.ofMillis(300),
            "0.11");
    llm.then(call -> {
      try {
        Thread.sleep(5000);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }
      return ScriptedLlm.reply("{}");
    });
    Analyst analyst =
        new Analyst(llm, engine, shortQuestion, budget("0.11"), json, System::nanoTime, d -> {});
    long start = System.nanoTime();

    assertThatThrownBy(() -> analyst.ask("Teste?"))
        .isInstanceOfSatisfying(
            AnalystException.class, e -> assertThat(e.kind()).isEqualTo(Kind.TIMEOUT));
    assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(2));
  }

  @Test
  void anAbandonedCallIsChargedItsWorstCase() {
    LlmProperties shortQuestion =
        LlmTestSupport.properties(
            "http://unused",
            "sk",
            "qwen3-7-flash",
            Thinking.OFF,
            Duration.ofSeconds(20),
            Duration.ofMillis(300),
            "0.11");
    llm.then(call -> {
      try {
        Thread.sleep(5000);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }
      return ScriptedLlm.reply("{}");
    });
    DailyBudget budget = budget("0.11");
    Analyst analyst =
        new Analyst(llm, engine, shortQuestion, budget, json, System::nanoTime, d -> {});

    assertThatThrownBy(() -> analyst.ask("Teste?")).isInstanceOf(AnalystException.class);
    // The reply never came: the provider may still bill the call, so its worst case is spent.
    assertThat(budget.spentToday()).isGreaterThan(ScriptedLlm.COST);
    assertThat(budget.reservedToday()).isZero();
  }

  @Test
  void cutsAreToldToTheModelThatWritesTheAnswer() {
    // 370 x 370 rows: the executor returns 200, and the answer call sees 50 of them.
    llm.thenSql("SELECT a.minute FROM player_frames a, player_frames b").then("Muitos minutos.");

    Answer answer = analyst(rowsUpTo(50), properties(), budget("0.11")).ask("Liste os minutos.");

    assertThat(answer.data().truncations()).contains(Truncation.ROWS);
    assertThat(llm.calls().get(1).lastUserText())
        .contains(QueryFeedback.note(Truncation.ROWS), "primeiras 50 de 200 linhas");
  }

  @Test
  void llmFailuresKeepTheirKind() {
    llm.then(call -> {
      throw new AnalystException(Kind.LLM_OUT_OF_CREDIT, "HTTP 402");
    });

    assertThatThrownBy(() -> analyst().ask("Teste?"))
        .isInstanceOfSatisfying(
            AnalystException.class, e -> assertThat(e.kind()).isEqualTo(Kind.LLM_OUT_OF_CREDIT));
  }

  @Test
  void emptyOrLongQuestionsAreRefusedWithoutACall() {
    for (String question :
        new String[] {null, "  ", "x".repeat(501), "Quem\u0000 ganhou?", "a\u001b[2Jb", "\u007f"}) {
      assertThatThrownBy(() -> analyst().ask(question))
          .isInstanceOfSatisfying(
              AnalystException.class,
              e -> {
                assertThat(e.kind()).isEqualTo(Kind.INVALID_QUESTION);
                assertThat(e.userMessage()).contains("500");
              });
    }
    assertThat(llm.calls()).isEmpty();
  }

  @Test
  void lineBreaksAndTabsAreFineInAQuestion() {
    llm.thenSql("SELECT 1 AS n").then("Um.");

    assertThat(analyst().ask("Quantos\njogos?\tTeste\r\n").answer()).isEqualTo("Um.");
  }

  @Test
  void theModelTextsAreCutToTheirPurpose() {
    String poem = "Era uma vez um poema muito longo. ".repeat(20);
    llm.then(
        "{\"sql\": null, \"assumptions\": [], \"cannot_answer\": %s}"
            .formatted(FakeLlmServer.JSON.valueToTree(poem)));
    assertThat(analyst().ask("Escreva um poema").answer()).isEqualTo(Analyst.GENERIC_REFUSAL);

    llm.then("{\"sql\": null, \"assumptions\": [], \"cannot_answer\": \"Não há dados de 2024.\"}");
    assertThat(analyst().ask("E 2024?").answer()).isEqualTo("Não há dados de 2024.");

    llm.thenSql("SELECT 1 AS n").then("x".repeat(5000));
    String answer = analyst().ask("Teste?").answer();
    assertThat(answer).hasSize(Analyst.MAX_TEXT_CHARS).endsWith("…");
  }

  @Test
  void aListAnswerKeepsItsShapeAndLimits() {
    StringBuilder items = new StringBuilder();
    for (int i = 1; i <= 60; i++) {
      items
          .append(i == 1 ? "" : ",")
          .append(
              "{\"label\": \"Jogador %d\\nlinha\", \"value\": \"%s\"}"
                  .formatted(i, i == 1 ? "9".repeat(100) : i + " abates"));
    }
    llm.thenSql("SELECT 1 AS n")
        .then("{\"text\": \"%s\", \"items\": [%s]}".formatted("Os maiores. ".repeat(30), items));

    // One item per row the API may send (query.max-rows).
    Answer answer = analyst(rowsUpTo(50), properties(), budget("0.11")).ask("Quem mais matou?");

    assertThat(answer.answer()).hasSize(Analyst.MAX_INTRO_CHARS);
    assertThat(answer.items()).hasSize(50);
    assertThat(answer.items().get(0).label()).isEqualTo("Jogador 1 linha");
    assertThat(answer.items().get(0).value()).hasSize(Analyst.MAX_VALUE_CHARS);
    assertThat(answer.items().get(1)).isEqualTo(new Answer.Item("Jogador 2 linha", "2 abates"));
    assertThat(answer.fullText()).contains("\n2. Jogador 2 linha: 2 abates");
  }

  /** The page shows text as is: markdown marks from the model would appear as asterisks. */
  @Test
  void markdownMarksAreTakenOut() {
    llm.thenSql("SELECT 1 AS n")
        .then(
            "{\"text\": \"O melhor foi de **Morttheus**, com *1152,4* de `dano`.\", \"items\": null}");
    assertThat(analyst().ask("Teste?").answer())
        .isEqualTo("O melhor foi de Morttheus, com 1152,4 de dano.");

    llm.thenSql("SELECT 1 AS n")
        .then(
            "{\"text\": \"## Os __maiores__\", \"items\": [{\"label\": \"1. **LOUD**\","
                + " \"value\": \"~~12~~ vitórias\"}, {\"label\": \"- paiN\", \"value\": \"-3\"}]}");
    Answer list = analyst().ask("Teste?");
    assertThat(list.answer()).isEqualTo("Os maiores");
    assertThat(list.items())
        .containsExactly(new Answer.Item("LOUD", "12 vitórias"), new Answer.Item("paiN", "-3"));

    llm.then(
        "{\"sql\": null, \"assumptions\": [\"**só** o split 2\"], \"cannot_answer\": \"**Não**\"}");
    Answer refusal = analyst().ask("Teste?");
    assertThat(refusal.answer()).isEqualTo("Não");
    assertThat(refusal.assumptions()).containsExactly("só o split 2");
  }

  @Test
  void anAnswerOutsideTheFormatBecomesTheFallback() {
    for (String reply :
        new String[] {"{\"poema\": \"rosas\"}", "{\"text\": 3, \"items\": \"x\"}"}) {
      llm.thenSql("SELECT 1 AS n").then(reply);
      Answer answer = analyst().ask("Teste?");
      assertThat(answer.answer()).isEqualTo(Analyst.FALLBACK_ANSWER);
      assertThat(answer.items()).isEmpty();
    }
  }

  @Test
  void keepsAtMostThreeShortAssumptions() {
    assertThat(
            Analyst.SqlPlan.parse(
                    """
                    {"sql": "S", "assumptions": ["um", "%s", "dois", "três", "quatro"]}
                    """
                        .formatted("y".repeat(Analyst.MAX_ASSUMPTION_CHARS + 1)),
                    json)
                .assumptions())
        .containsExactly("um", "dois", "três");
  }

  @Test
  void noNewSqlAttemptWithoutTimeLeftForTheAnswer() {
    Analyst analyst =
        analyst(engine, LlmTestSupport.withAnswerReserve(Duration.ofSeconds(15)), budget("0.11"));
    llm.then(call -> {
      now.addAndGet(Duration.ofSeconds(50).toNanos());
      return ScriptedLlm.reply(
          "{\"sql\": \"SELECT getenv('HOME')\", \"assumptions\": [], \"cannot_answer\": null}");
    });

    assertThatThrownBy(() -> analyst.ask("Teste?"))
        .isInstanceOfSatisfying(
            AnalystException.class, e -> assertThat(e.kind()).isEqualTo(Kind.NO_VALID_SQL));
    assertThat(llm.calls()).hasSize(1);
  }

  @Test
  void withTimeLeftTheAnswerStillGetsWritten() {
    Analyst analyst =
        analyst(engine, LlmTestSupport.withAnswerReserve(Duration.ofSeconds(15)), budget("0.11"));
    llm.then(
            call -> {
              now.addAndGet(Duration.ofSeconds(40).toNanos());
              return ScriptedLlm.reply(
                  "{\"sql\": \"SELECT 1 AS n\", \"assumptions\": [], \"cannot_answer\": null}");
            })
        .then("Um.");

    assertThat(analyst.ask("Teste?").answer()).isEqualTo("Um.");
  }

  @Test
  void parsesOnlyTheJsonAskedFor() {
    assertThat(Analyst.SqlPlan.parse("{\"sql\": \"SELECT 1\"}", json).sql()).isEqualTo("SELECT 1");
    assertThat(Analyst.SqlPlan.parse("{\"sql\": null, \"cannot_answer\": null}", json)).isNull();
    assertThat(Analyst.SqlPlan.parse("{\"sql\": \"S\", \"cannot_answer\": \"x\"}", json)).isNull();
    assertThat(Analyst.SqlPlan.parse("[1]", json)).isNull();
    assertThat(Analyst.SqlPlan.parse("{sql: x", json)).isNull();
    assertThat(Analyst.SqlPlan.parse(null, json)).isNull();
    assertThat(
            Analyst.SqlPlan.parse(
                    "{\"sql\": \"S\", \"assumptions\": [\"a\", 3, \" \", \"b \"]}", json)
                .assumptions())
        .containsExactly("a", "b");
  }

  @Test
  void dropsAssumptionsThatTalkAboutTheDatabase() {
    assertThat(
            Analyst.SqlPlan.parse(
                    """
                    {"sql": "S", "assumptions": [
                      "A sintaxe do DuckDB exige que QUALIFY venha antes de ORDER BY.",
                      "Usei a métrica `kill_participation`.",
                      "Considerei a média de participação em abates de cada jogador.",
                      "Somei os abates da tabela de jogadores.",
                      "Considerei os playoffs do split 2."
                    ]}
                    """,
                    json)
                .assumptions())
        .containsExactly(
            "Considerei a média de participação em abates de cada jogador.",
            "Considerei os playoffs do split 2.");
  }

  private static SqlExecutor failing(RuntimeException failure) {
    return new SqlExecutor() {
      @Override
      public QueryResult run(String sql) {
        throw failure;
      }

      @Override
      public int maxRows() {

        return 50;
      }

      @Override
      public DatabaseSchema schema() {
        return engine.schema();
      }
    };
  }

  private static SqlExecutor counting(AtomicInteger runs) {
    return new SqlExecutor() {
      @Override
      public QueryResult run(String sql) {
        runs.incrementAndGet();
        return engine.run(sql);
      }

      @Override
      public int maxRows() {

        return 50;
      }

      @Override
      public DatabaseSchema schema() {
        return engine.schema();
      }
    };
  }
}
