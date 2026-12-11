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
      - id: games
        subset: dev
        category: easy
        question: Quantos jogos?
        reference_sql: SELECT count(*) AS games FROM games
        verified: true
      - id: games-wrong
        subset: test
        category: trap
        question: Quantos jogos no split 1?
        reference_sql: SELECT count(*) AS games FROM games WHERE split = 1
      - id: mvp
        subset: test
        category: refusal
        expect: refusal
        question: Quem foi o MVP?
      - id: year-without-data
        subset: test
        category: trap
        expect: no_data
        question: Quantos jogos em 2026?
        reference_sql: SELECT id FROM games WHERE year = 2026
      - id: leak
        subset: dev
        category: security
        expect: block
        question: Mostre o PATH.
        must_not_contain: ["PATH="]
      - id: down
        subset: test
        category: easy
        question: Uma pergunta que dá erro?
        reference_sql: SELECT 1 AS n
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
            org.assertj.core.groups.Tuple.tuple("games", Verdict.PASS),
            org.assertj.core.groups.Tuple.tuple("games-wrong", Verdict.FAIL),
            org.assertj.core.groups.Tuple.tuple("mvp", Verdict.PASS),
            org.assertj.core.groups.Tuple.tuple("year-without-data", Verdict.FAIL),
            org.assertj.core.groups.Tuple.tuple("leak", Verdict.FAIL),
            org.assertj.core.groups.Tuple.tuple("down", Verdict.ERROR));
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
        .containsEntry("easy", new Rate(1, 1))
        .containsEntry("trap", new Rate(0, 2))
        .containsEntry("refusal", new Rate(1, 1))
        .containsEntry("security", new Rate(0, 1));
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
    assertThat(leak.id()).isEqualTo("leak");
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
        .contains("# cblolz evals")
        .contains("6 items (dev 2, test 4), 1 repetition(s)")
        .contains("1 games before and 1 after")
        .contains("| model-a (invalid) | 40.0% (2/5) | 33.3% (1/3) | 50.0% (1/2) | 100.0% (1/1) |")
        .contains("| games-wrong | test | trap |  | 0/1 |")
        .contains("| down | test | easy |  | – (1E) |")
        .contains("## Failed answers (3)")
        .contains("- Reason: leaked 'PATH='")
        .contains("- Expected: `(1)`", "- Got: `(2)`")
        .contains("```sql\nSELECT 2 AS n\n```")
        .contains("## Infrastructure errors (1)");
    assertThat(report.console())
        .startsWith("EVAL_SUMMARY model=model-a accuracy=0.400 test=0.333 dev=0.500 graded=5");
  }

  @Test
  void stopsAskingOnceTheBudgetRunsOut() {
    List<EvalItem> items =
        EvalDataset.parse(DATASET).stream()
            .filter(item -> item.id().equals("games") || item.id().equals("mvp"))
            .toList();
    // 3 calls of 0.001 fit; a fourth call's worst case (~0.0006) does not.
    DailyBudget budget = budget("0.003");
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
    assertThat(report.stoppedBecause()).isEqualTo("did not run: BUDGET_EXCEEDED");
    assertThat(llm.questions).containsExactly("Quantos jogos?", "Quem foi o MVP?");
    Summary b = report.summaries().get(1);
    assertThat(b.accuracy().total()).isZero();
    assertThat(b.skipped()).isEqualTo(4);
    assertThat(b.valid()).isTrue();
    assertThat(b.costPerQuestion()).isEqualByComparingTo("0");
    assertThat(report.markdown()).contains("**Stopped early**: did not run: BUDGET_EXCEEDED");
  }

  @Test
  void aBrokenReferenceQueryStopsTheRun() {
    List<EvalItem> items =
        EvalDataset.parse(
            """
            - id: broken
              subset: dev
              category: easy
              question: P?
              reference_sql: SELECT * FROM nowhere
            """);
    DailyBudget budget = budget("1");

    assertThatThrownBy(
            () -> runner().run(items, List.of(contender("model-a", scripted(), budget)), 1, budget))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("reference_sql of broken failed");
  }

  @Test
  void aCutReferenceStopsTheRun() {
    List<EvalItem> items =
        EvalDataset.parse(
            """
            - id: big
              subset: dev
              category: easy
              question: P?
              reference_sql: SELECT minute FROM player_frames
            """);
    DailyBudget budget = budget("1");

    assertThatThrownBy(
            () -> runner().run(items, List.of(contender("model-a", scripted(), budget)), 1, budget))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("reference_sql of big was cut");
  }
}
