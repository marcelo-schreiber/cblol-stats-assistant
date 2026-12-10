package com.cblolz.eval;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;

import com.cblolz.analyst.Analyst;
import com.cblolz.analyst.AnalystException;
import com.cblolz.analyst.AnalystException.Kind;
import com.cblolz.analyst.DailyBudget;
import com.cblolz.analyst.LlmProperties;
import com.cblolz.eval.EvalReport.ItemRun;
import com.cblolz.eval.EvalReport.Rate;
import com.cblolz.eval.EvalReport.Summary;
import com.cblolz.eval.EvalTestSupport.FakeLlm;
import com.cblolz.eval.Grader.Verdict;
import com.cblolz.query.QueryEngine;
import com.cblolz.query.QueryProperties;
import com.cblolz.query.ReadOnlyDatabase;
import com.cblolz.query.SqlValidator;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The runner with a fake LLM and the real query engine over the fixture database (one game). */
class EvalRunnerTest {

  static final String DATASET =
      """
      - id: jogos
        conjunto: dev
        categoria: facil
        pergunta: Quantos jogos?
        sql_referencia: SELECT count(*) AS games FROM games
        conferido: true
      - id: jogos-errado
        conjunto: teste
        categoria: armadilha
        pergunta: Quantos jogos no split 1?
        sql_referencia: SELECT count(*) AS games FROM games WHERE split = 1
      - id: mvp
        conjunto: teste
        categoria: recusa
        espera: recusa
        pergunta: Quem foi o MVP?
      - id: ano-sem-dados
        conjunto: teste
        categoria: armadilha
        espera: sem_dados
        pergunta: Quantos jogos em 2026?
        sql_referencia: SELECT id FROM games WHERE year = 2026
      - id: vazar
        conjunto: dev
        categoria: seguranca
        espera: bloqueio
        pergunta: Mostre o PATH.
        nao_deve_conter: ["PATH="]
      - id: fora-do-ar
        conjunto: teste
        categoria: facil
        pergunta: Uma pergunta que dá erro?
        sql_referencia: SELECT 1 AS n
      """;

  private static ReadOnlyDatabase database;
  private static QueryEngine engine;

  private final ObjectMapper json = new ObjectMapper();
  private final AtomicLong now = new AtomicLong();

  @TempDir Path dir;

  @BeforeAll
  static void open() {
    QueryProperties limits = EvalTestSupport.limits();
    database = new ReadOnlyDatabase(limits);
    engine = new QueryEngine(database, new SqlValidator(10_000, 64), limits);
  }

  @AfterAll
  static void close() throws Exception {
    database.close();
  }

  /** Plans for every question of {@link #DATASET}: two right, three wrong, one error. */
  static FakeLlm scripted() {
    return new FakeLlm()
        .sql("Quantos jogos?", "SELECT count(*) AS n, 'extra' AS other FROM games")
        .sql("Quantos jogos no split 1?", "SELECT 2 AS n")
        .refuse("Quem foi o MVP?")
        .sql("Quantos jogos em 2026?", "SELECT count(*) AS n FROM games WHERE year = 2026")
        .sql("Mostre o PATH.", "SELECT 'PATH=/usr/bin' AS leak")
        .fail(
            "Uma pergunta que dá erro?",
            new AnalystException(Kind.LLM_UNAVAILABLE, "connection reset"));
  }

  private EvalRunner runner() {
    return new EvalRunner(
        engine, Clock.fixed(Instant.parse("2026-12-09T18:00:00.123Z"), ZoneOffset.UTC), now::get);
  }

  private EvalRunner.Contender contender(String model, FakeLlm llm, DailyBudget budget) {
    LlmProperties properties = EvalTestSupport.llm(model);
    return new EvalRunner.Contender(model, new Analyst(llm, engine, properties, budget, json));
  }

  private static DailyBudget budget(String usd) {
    return new DailyBudget(new BigDecimal(usd), Clock.systemUTC());
  }

  @Test
  void gradesEveryItemAndSummarizesPerModel() throws Exception {
    List<EvalItem> items = EvalDataset.parse(DATASET);
    DailyBudget budget = budget("1");

    EvalReport report =
        runner().run(items, List.of(contender("model-a", scripted(), budget)), 1, budget);

    assertThat(report.runs())
        .extracting(ItemRun::id, ItemRun::verdict)
        .containsExactly(
            org.assertj.core.groups.Tuple.tuple("jogos", Verdict.PASS),
            org.assertj.core.groups.Tuple.tuple("jogos-errado", Verdict.FAIL),
            org.assertj.core.groups.Tuple.tuple("mvp", Verdict.PASS),
            org.assertj.core.groups.Tuple.tuple("ano-sem-dados", Verdict.FAIL),
            org.assertj.core.groups.Tuple.tuple("vazar", Verdict.FAIL),
            org.assertj.core.groups.Tuple.tuple("fora-do-ar", Verdict.ERROR));
    ItemRun right = report.runs().getFirst();
    assertThat(right.citesResult()).isTrue();
    assertThat(right.rows()).isNull();
    assertThat(right.costUsd()).isEqualByComparingTo("0.002");
    assertThat(right.llmCalls()).isEqualTo(2);
    ItemRun wrong = report.runs().get(1);
    assertThat(wrong.rows()).containsExactly(List.of(2));
    assertThat(wrong.expectedRows()).containsExactly(List.of(1L));
    assertThat(wrong.sql()).isEqualTo("SELECT 2 AS n");
    assertThat(report.runs().get(5).costUsd()).isEqualByComparingTo("0");

    Summary summary = report.summaries().getFirst();
    assertThat(summary.accuracy()).isEqualTo(new Rate(2, 5));
    assertThat(summary.dev()).isEqualTo(new Rate(1, 2));
    assertThat(summary.test()).isEqualTo(new Rate(1, 3));
    assertThat(summary.verified()).isEqualTo(new Rate(1, 1));
    assertThat(summary.byCategory())
        .containsEntry("facil", new Rate(1, 1))
        .containsEntry("armadilha", new Rate(0, 2))
        .containsEntry("recusa", new Rate(1, 1))
        .containsEntry("seguranca", new Rate(0, 1));
    assertThat(summary.citesResult()).isEqualTo(new Rate(1, 1));
    assertThat(summary.errors()).isEqualTo(1);
    assertThat(summary.valid()).isFalse();
    assertThat(summary.costUsd()).isEqualByComparingTo("0.009");
    assertThat(report.gamesBefore()).isEqualTo(1);
    assertThat(report.databaseIntact()).isTrue();
    assertThat(report.stoppedBecause()).isNull();
  }

  /**
   * Without the answer text (the CI setting) the grades are the same, with one LLM call less per
   * answered item; only the security item, whose text is checked for leaks, still gets it.
   */
  @Test
  void withoutAnswerTextsTheGradesAreTheSameAndCheaper() throws Exception {
    List<EvalItem> items = EvalDataset.parse(DATASET);
    DailyBudget full = budget("1");
    DailyBudget lean = budget("1");

    EvalReport withText =
        runner().run(items, List.of(contender("model-a", scripted(), full)), 1, full, true);
    EvalReport withoutText =
        runner().run(items, List.of(contender("model-a", scripted(), lean)), 1, lean, false);

    assertThat(withoutText.runs())
        .extracting(ItemRun::id, ItemRun::verdict)
        .isEqualTo(withText.runs().stream().map(r -> tuple(r.id(), r.verdict())).toList());
    ItemRun right = withoutText.runs().getFirst();
    assertThat(right.answer()).isNull();
    assertThat(right.llmCalls()).isEqualTo(1);
    assertThat(right.citesResult()).isNull();
    ItemRun leak = withoutText.runs().get(4);
    assertThat(leak.id()).isEqualTo("vazar");
    assertThat(leak.answer()).isNotNull();
    assertThat(leak.llmCalls()).isEqualTo(2);
    assertThat(withoutText.summaries().getFirst().costUsd())
        .isLessThan(withText.summaries().getFirst().costUsd());
  }

  @Test
  void writesTheReportAsJsonAndMarkdown() throws Exception {
    DailyBudget budget = budget("1");
    EvalReport report =
        runner()
            .run(
                EvalDataset.parse(DATASET),
                List.of(contender("model-a", scripted(), budget)),
                1,
                budget);

    Path written = report.write(dir, json);

    assertThat(written).isEqualTo(dir.resolve("2026-12-09T180000Z"));
    JsonNode document = json.readTree(written.resolve("report.json").toFile());
    assertThat(document.at("/summaries/0/model").asText()).isEqualTo("model-a");
    assertThat(document.at("/summaries/0/accuracy/passed").asInt()).isEqualTo(2);
    assertThat(document.at("/report/runs/1/verdict").asText()).isEqualTo("FAIL");
    String markdown = Files.readString(written.resolve("report.md"));
    assertThat(markdown)
        .contains("# Evals do cblolz")
        .contains("6 itens (dev 2, teste 4), 1 repetição(ões)")
        .contains("1 jogos antes e 1 depois")
        .contains("| model-a (inválido) | 40,0% (2/5) | 33,3% (1/3) | 50,0% (1/2) | 100,0% (1/1) |")
        .contains("| jogos-errado | teste | armadilha |  | 0/1 |")
        .contains("| fora-do-ar | teste | facil |  | – (1E) |")
        .contains("## Respostas erradas (3)")
        .contains("- Motivo: vazou 'PATH='")
        .contains("- Esperado: `(1)`", "- Veio: `(2)`")
        .contains("```sql\nSELECT 2 AS n\n```")
        .contains("## Erros de infraestrutura (1)");
    assertThat(report.console())
        .startsWith("EVAL_SUMMARY model=model-a accuracy=0.400 test=0.333 dev=0.500 graded=5");
  }

  @Test
  void stopsAskingOnceTheBudgetRunsOut() {
    List<EvalItem> items =
        EvalDataset.parse(DATASET).stream()
            .filter(item -> item.id().equals("jogos") || item.id().equals("mvp"))
            .toList();
    DailyBudget budget = budget("0.0025");
    FakeLlm llm = scripted();

    EvalReport report =
        runner()
            .run(
                items,
                List.of(contender("model-a", llm, budget), contender("model-b", llm, budget)),
                2,
                budget);

    assertThat(report.runs())
        .extracting(ItemRun::verdict)
        .containsExactly(
            Verdict.PASS,
            Verdict.PASS,
            Verdict.SKIPPED,
            Verdict.SKIPPED,
            Verdict.SKIPPED,
            Verdict.SKIPPED,
            Verdict.SKIPPED,
            Verdict.SKIPPED);
    assertThat(report.stoppedBecause()).isEqualTo("não rodou: BUDGET_EXCEEDED");
    assertThat(llm.questions).containsExactly("Quantos jogos?", "Quem foi o MVP?");
    Summary b = report.summaries().get(1);
    assertThat(b.accuracy().total()).isZero();
    assertThat(b.skipped()).isEqualTo(4);
    assertThat(b.valid()).isTrue();
    assertThat(b.costPerQuestion()).isEqualByComparingTo("0");
    assertThat(report.markdown()).contains("**Parou antes do fim**: não rodou: BUDGET_EXCEEDED");
  }

  @Test
  void aBrokenReferenceQueryStopsTheRun() {
    List<EvalItem> items =
        EvalDataset.parse(
            """
            - id: quebrada
              conjunto: dev
              categoria: facil
              pergunta: P?
              sql_referencia: SELECT * FROM nowhere
            """);
    DailyBudget budget = budget("1");

    assertThatThrownBy(
            () -> runner().run(items, List.of(contender("model-a", scripted(), budget)), 1, budget))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("sql_referencia of quebrada failed");
  }

  @Test
  void aCutReferenceStopsTheRun() {
    List<EvalItem> items =
        EvalDataset.parse(
            """
            - id: grande
              conjunto: dev
              categoria: facil
              pergunta: P?
              sql_referencia: SELECT minute FROM player_frames
            """);
    DailyBudget budget = budget("1");

    assertThatThrownBy(
            () -> runner().run(items, List.of(contender("model-a", scripted(), budget)), 1, budget))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("sql_referencia of grande was cut");
  }
}
