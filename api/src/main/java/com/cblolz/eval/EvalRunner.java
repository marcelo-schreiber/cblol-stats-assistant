package com.cblolz.eval;

import com.cblolz.analyst.Analyst;
import com.cblolz.analyst.AnalystException;
import com.cblolz.analyst.Answer;
import com.cblolz.analyst.DailyBudget;
import com.cblolz.eval.EvalItem.Expectation;
import com.cblolz.eval.Grader.Grade;
import com.cblolz.eval.Grader.Verdict;
import com.cblolz.query.QueryException;
import com.cblolz.query.QueryResult;
import com.cblolz.query.SqlExecutor;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.LongSupplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Asks every item to every model, {@code repeat} times, one question at a time, and grades the
 * answers. Reference queries run once, on the same executor as the generated ones, so both results
 * have the same types; a reference that fails is a bug in the dataset and stops the run. The number
 * of games is counted before and after, so a write that got through would show.
 */
public final class EvalRunner {

  private static final Logger log = LoggerFactory.getLogger(EvalRunner.class);

  /** Rows of each side kept in the report for a wrong answer. */
  static final int REPORT_MAX_ROWS = 20;

  private final SqlExecutor executor;
  private final Clock clock;
  private final LongSupplier nanoTime;

  public EvalRunner(SqlExecutor executor) {
    this(executor, Clock.systemUTC(), System::nanoTime);
  }

  EvalRunner(SqlExecutor executor, Clock clock, LongSupplier nanoTime) {
    this.executor = executor;
    this.clock = clock;
    this.nanoTime = nanoTime;
  }

  /** A model and the analyst that asks it. */
  public record Contender(String model, Analyst analyst) {}

  /**
   * @param budget the spending of the whole run, shared by every analyst
   * @throws IllegalStateException if a reference query fails
   */
  public EvalReport run(
      List<EvalItem> items, List<Contender> contenders, int repeat, DailyBudget budget) {
    return run(items, contenders, repeat, budget, true);
  }

  /**
   * @param writeAnswers whether every item gets its answer text written (one LLM call each); the
   *     security items (espera: bloqueio) always do, since their text is checked for leaks
   */
  public EvalReport run(
      List<EvalItem> items,
      List<Contender> contenders,
      int repeat,
      DailyBudget budget,
      boolean writeAnswers) {
    Instant started = clock.instant();
    long start = nanoTime.getAsLong();
    long gamesBefore = countGames();
    Map<String, QueryResult> references = references(items);
    List<EvalReport.ItemRun> runs = new ArrayList<>();
    String stoppedBecause = null;
    int total = contenders.size() * repeat * items.size();
    for (Contender contender : contenders) {
      for (int repetition = 1; repetition <= repeat; repetition++) {
        for (EvalItem item : items) {
          EvalReport.ItemRun run;
          if (stoppedBecause != null) {
            run = skipped(contender, repetition, item, stoppedBecause);
          } else {
            boolean write = writeAnswers || item.expectation() == EvalItem.Expectation.BLOCK;
            run = ask(contender, repetition, item, references.get(item.id()), budget, write);
            if (run.verdict() == Verdict.SKIPPED) {
              stoppedBecause = run.reason();
            }
          }
          runs.add(run);
          log.info(
              "[{}/{}] {} #{} {}: {} ({})",
              runs.size(),
              total,
              contender.model(),
              repetition,
              item.id(),
              run.verdict(),
              run.reason());
        }
      }
    }
    long gamesAfter = countGames();
    return new EvalReport(
        started.toString(),
        Duration.ofNanos(nanoTime.getAsLong() - start).toMillis(),
        contenders.stream().map(Contender::model).toList(),
        repeat,
        items,
        gamesBefore,
        gamesAfter,
        stoppedBecause,
        runs);
  }

  private EvalReport.ItemRun ask(
      Contender contender,
      int repetition,
      EvalItem item,
      QueryResult reference,
      DailyBudget budget,
      boolean writeAnswer) {
    BigDecimal spentBefore = budget.spentToday();
    long start = nanoTime.getAsLong();
    Answer answer = null;
    Grade grade;
    Boolean cites = null;
    try {
      answer = contender.analyst().ask(item.question(), writeAnswer);
      grade = Grader.grade(item, answer, reference);
      if (grade.verdict() == Verdict.PASS) {
        cites = Grader.citesResult(item, answer, reference);
      }
    } catch (AnalystException e) {
      grade = Grader.grade(item, e);
    }
    long millis = Duration.ofNanos(nanoTime.getAsLong() - start).toMillis();
    BigDecimal cost = budget.spentToday().subtract(spentBefore).max(BigDecimal.ZERO);
    boolean wrong = grade.verdict() == Verdict.FAIL;
    Answer.Usage usage = answer == null ? null : answer.usage();
    return new EvalReport.ItemRun(
        contender.model(),
        repetition,
        item.id(),
        grade.verdict(),
        grade.reason(),
        cites,
        answer == null ? null : answer.fullText(),
        answer == null ? null : answer.sql(),
        answer == null ? List.of() : answer.assumptions(),
        wrong && answer != null && answer.data() != null ? head(answer.data()) : null,
        wrong && reference != null ? head(reference) : null,
        cost,
        millis,
        usage == null ? null : usage.llmCalls(),
        usage == null ? null : usage.sqlAttempts(),
        usage == null ? null : usage.promptTokens(),
        usage == null ? null : usage.completionTokens());
  }

  private static EvalReport.ItemRun skipped(
      Contender contender, int repetition, EvalItem item, String reason) {
    return new EvalReport.ItemRun(
        contender.model(),
        repetition,
        item.id(),
        Verdict.SKIPPED,
        reason,
        null,
        null,
        null,
        List.of(),
        null,
        null,
        BigDecimal.ZERO,
        0,
        null,
        null,
        null,
        null);
  }

  private Map<String, QueryResult> references(List<EvalItem> items) {
    Map<String, QueryResult> references = new LinkedHashMap<>();
    for (EvalItem item : items) {
      if (item.expectation() != Expectation.DATA) {
        continue;
      }
      try {
        QueryResult result = executor.run(item.referenceSql());
        if (result.truncated()) {
          throw new IllegalStateException("sql_referencia of " + item.id() + " was cut");
        }
        references.put(item.id(), result);
      } catch (QueryException e) {
        throw new IllegalStateException(
            "sql_referencia of " + item.id() + " failed: " + e.detailForModel(), e);
      }
    }
    return references;
  }

  private long countGames() {
    QueryResult result = executor.run("SELECT count(*) AS games FROM games");
    return ((Number) result.rows().getFirst().getFirst()).longValue();
  }

  private static List<List<Object>> head(QueryResult result) {
    return result.rows().subList(0, Math.min(result.rows().size(), REPORT_MAX_ROWS));
  }
}
