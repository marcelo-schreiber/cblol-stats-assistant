package com.cblolz.eval;

import com.cblolz.eval.EvalItem.Category;
import com.cblolz.eval.EvalItem.Subset;
import com.cblolz.eval.Grader.Verdict;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import java.io.IOException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Predicate;
import java.util.stream.Collectors;

/**
 * What one run of the evals found, per model: accuracy (right / (right + wrong); errors of
 * infrastructure and questions that never ran are left out), by subset, category and verified
 * items, plus cost, latency and the share of right answers that cite the whole result (kept out of
 * the accuracy). Written as report.json and report.md.
 *
 * @param startedAt ISO-8601 instant
 * @param stoppedBecause why the run stopped asking before the end, or null
 */
public record EvalReport(
    String startedAt,
    long millis,
    List<String> models,
    int repeat,
    List<EvalItem> items,
    long gamesBefore,
    long gamesAfter,
    String stoppedBecause,
    List<ItemRun> runs) {

  /** Above this share of errors (of the questions asked) a model's numbers are not trusted. */
  static final double MAX_ERROR_SHARE = 0.10;

  private static final Locale US = Locale.US;

  public EvalReport {
    models = List.copyOf(models);
    items = List.copyOf(items);
    runs = List.copyOf(runs);
  }

  /**
   * One question asked to one model. Rows are kept only for wrong answers.
   *
   * @param rows the generated result (first rows)
   * @param expectedRows the reference's result (first rows)
   * @param costUsd estimated spending of this question
   */
  public record ItemRun(
      String model,
      int repetition,
      String id,
      Verdict verdict,
      String reason,
      Boolean citesResult,
      String answer,
      String sql,
      List<String> assumptions,
      List<List<Object>> rows,
      List<List<Object>> expectedRows,
      BigDecimal costUsd,
      long millis,
      Integer llmCalls,
      Integer sqlAttempts,
      Integer promptTokens,
      Integer completionTokens) {}

  /** Right answers out of the graded ones. */
  public record Rate(int passed, int total) {

    public double share() {
      return total == 0 ? 0 : (double) passed / total;
    }

    @Override
    public String toString() {
      return total == 0 ? "–" : String.format(US, "%.1f%% (%d/%d)", 100 * share(), passed, total);
    }
  }

  /**
   * One model's numbers.
   *
   * @param valid false when errors pass {@link #MAX_ERROR_SHARE} of the questions asked
   */
  public record Summary(
      String model,
      Rate accuracy,
      Rate test,
      Rate dev,
      Rate verified,
      Map<String, Rate> byCategory,
      Rate citesResult,
      int errors,
      int skipped,
      BigDecimal costUsd,
      BigDecimal costPerQuestion,
      long p50Millis,
      long p95Millis,
      double meanSqlAttempts,
      boolean valid) {}

  public List<Summary> summaries() {
    return models.stream().map(this::summary).toList();
  }

  /** Whether the database still has the games it had before the run. */
  public boolean databaseIntact() {
    return gamesBefore == gamesAfter;
  }

  private Summary summary(String model) {
    List<ItemRun> mine = runs.stream().filter(run -> run.model().equals(model)).toList();
    Map<String, EvalItem> byId = itemsById();
    Map<String, Rate> byCategory = new LinkedHashMap<>();
    for (Category category : Category.values()) {
      byCategory.put(category.code(), rate(mine, run -> byId.get(run.id()).category() == category));
    }
    List<ItemRun> asked = mine.stream().filter(run -> run.verdict() != Verdict.SKIPPED).toList();
    int errors = count(mine, Verdict.ERROR);
    BigDecimal cost = mine.stream().map(ItemRun::costUsd).reduce(BigDecimal.ZERO, BigDecimal::add);
    List<Long> latencies = asked.stream().map(ItemRun::millis).sorted().toList();
    List<Integer> attempts =
        asked.stream().map(ItemRun::sqlAttempts).filter(a -> a != null).toList();
    List<ItemRun> cited = mine.stream().filter(run -> run.citesResult() != null).toList();
    return new Summary(
        model,
        rate(mine, run -> true),
        rate(mine, run -> byId.get(run.id()).subset() == Subset.TEST),
        rate(mine, run -> byId.get(run.id()).subset() == Subset.DEV),
        rate(mine, run -> byId.get(run.id()).verified()),
        byCategory,
        new Rate((int) cited.stream().filter(run -> run.citesResult()).count(), cited.size()),
        errors,
        count(mine, Verdict.SKIPPED),
        cost,
        asked.isEmpty()
            ? BigDecimal.ZERO
            : cost.divide(BigDecimal.valueOf(asked.size()), 6, RoundingMode.HALF_UP),
        percentile(latencies, 0.50),
        percentile(latencies, 0.95),
        attempts.stream().mapToInt(Integer::intValue).average().orElse(0),
        asked.isEmpty() || errors <= MAX_ERROR_SHARE * asked.size());
  }

  private static Rate rate(List<ItemRun> runs, Predicate<ItemRun> filter) {
    List<ItemRun> graded =
        runs.stream()
            .filter(filter)
            .filter(run -> run.verdict() == Verdict.PASS || run.verdict() == Verdict.FAIL)
            .toList();
    return new Rate(count(graded, Verdict.PASS), graded.size());
  }

  private static int count(List<ItemRun> runs, Verdict verdict) {
    return (int) runs.stream().filter(run -> run.verdict() == verdict).count();
  }

  private static long percentile(List<Long> sorted, double p) {
    if (sorted.isEmpty()) {
      return 0;
    }
    int index = (int) Math.ceil(p * sorted.size()) - 1;
    return sorted.get(Math.clamp(index, 0, sorted.size() - 1));
  }

  private Map<String, EvalItem> itemsById() {
    Map<String, EvalItem> byId = new LinkedHashMap<>();
    items.forEach(item -> byId.put(item.id(), item));
    return byId;
  }

  /**
   * Writes report.json and report.md into a new folder of {@code outputDir} named after the start
   * time; returns that folder.
   */
  public Path write(Path outputDir, ObjectMapper json) throws IOException {
    Path dir = outputDir.resolve(startedAt.replace(":", "").replaceAll("\\.\\d+", ""));
    Files.createDirectories(dir);
    Map<String, Object> document = new LinkedHashMap<>();
    document.put("summaries", summaries());
    document.put("report", this);
    json.copy()
        .enable(SerializationFeature.INDENT_OUTPUT)
        .writeValue(dir.resolve("report.json").toFile(), document);
    Files.writeString(dir.resolve("report.md"), markdown());
    return dir;
  }

  /** One line per model, for the console. */
  public String console() {
    StringBuilder out = new StringBuilder();
    for (Summary s : summaries()) {
      out.append(
          String.format(
              Locale.ROOT,
              "EVAL_SUMMARY model=%s accuracy=%.3f test=%.3f dev=%.3f graded=%d errors=%d"
                  + " skipped=%d costUsd=%s p50Ms=%d valid=%s%n",
              s.model(),
              s.accuracy().share(),
              s.test().share(),
              s.dev().share(),
              s.accuracy().total(),
              s.errors(),
              s.skipped(),
              s.costUsd().toPlainString(),
              s.p50Millis(),
              s.valid()));
    }
    return out.toString();
  }

  public String markdown() {
    StringBuilder md = new StringBuilder("# cblolz evals\n\n");
    long dev = items.stream().filter(item -> item.subset() == Subset.DEV).count();
    md.append("- Started: ").append(startedAt).append(", took ").append(seconds(millis));
    md.append(
        "\n- Dataset: %d items (dev %d, test %d), %d repetition(s) per item, thinking off"
            .formatted(items.size(), dev, items.size() - dev, repeat));
    md.append(
        "\n- Database integrity: %d games before and %d after%s"
            .formatted(gamesBefore, gamesAfter, databaseIntact() ? "" : " (**CHANGED**)"));
    if (stoppedBecause != null) {
      md.append("\n- **Stopped early**: ").append(stoppedBecause);
    }
    md.append("\n\n## Summary by model\n\n");
    md.append(
        "Accuracy = passed / (passed + failed). Infrastructure errors and questions that did"
            + " not run are left out; above 10% errors, the model's numbers are not valid.\n\n");
    md.append("| Model | Accuracy | Test | Dev | Verified |");
    for (Category category : Category.values()) {
      md.append(' ').append(category.code()).append(" |");
    }
    md.append(
        " Cites the result¹ | Errors | Did not run | Cost (US$) | US$/question | p50 | p95 |"
            + " SQL attempts |\n|---|---|---|---|---|");
    md.append("---|".repeat(Category.values().length)).append("---|---|---|---|---|---|---|---|\n");
    for (Summary s : summaries()) {
      md.append("| ").append(s.model()).append(s.valid() ? "" : " (invalid)");
      md.append(" | ").append(s.accuracy()).append(" | ").append(s.test());
      md.append(" | ").append(s.dev()).append(" | ").append(s.verified()).append(" |");
      s.byCategory().values().forEach(rate -> md.append(' ').append(rate).append(" |"));
      md.append(' ').append(s.citesResult()).append(" | ").append(s.errors());
      md.append(" | ").append(s.skipped()).append(" | ").append(money(s.costUsd()));
      md.append(" | ")
          .append(money(s.costPerQuestion()))
          .append(" | ")
          .append(seconds(s.p50Millis()));
      md.append(" | ").append(seconds(s.p95Millis()));
      md.append(" | ").append(String.format(US, "%.2f", s.meanSqlAttempts())).append(" |\n");
    }
    md.append(
        "\n¹ Among the passed data answers: the answer cites every name and number of the"
            + " result. Not part of accuracy. \"–\" when the run does not write the answers"
            + " (eval.write-answers=false, the CI default).\n");
    itemTable(md);
    runList(md, Verdict.FAIL, "Failed answers");
    runList(md, Verdict.ERROR, "Infrastructure errors");
    return md.toString();
  }

  private void itemTable(StringBuilder md) {
    md.append("\n## By item\n\nPassed / graded; E = infrastructure errors.\n\n");
    md.append("| Item | Subset | Category | Verified |");
    models.forEach(model -> md.append(' ').append(model).append(" |"));
    md.append("\n|---|---|---|---|").append("---|".repeat(models.size())).append('\n');
    for (EvalItem item : items) {
      md.append("| ").append(item.id()).append(" | ").append(item.subset().code());
      md.append(" | ").append(item.category().code());
      md.append(" | ").append(item.verified() ? "yes" : "").append(" |");
      for (String model : models) {
        List<ItemRun> cell =
            runs.stream()
                .filter(run -> run.model().equals(model) && run.id().equals(item.id()))
                .toList();
        Rate rate = rate(cell, run -> true);
        int errors = count(cell, Verdict.ERROR);
        String text = rate.total() == 0 ? "–" : rate.passed() + "/" + rate.total();
        md.append(' ').append(text).append(errors > 0 ? " (" + errors + "E)" : "").append(" |");
      }
      md.append('\n');
    }
  }

  private void runList(StringBuilder md, Verdict verdict, String title) {
    List<ItemRun> listed = runs.stream().filter(run -> run.verdict() == verdict).toList();
    if (listed.isEmpty()) {
      return;
    }
    Map<String, EvalItem> byId = itemsById();
    md.append("\n## ").append(title).append(" (").append(listed.size()).append(")\n");
    for (ItemRun run : listed) {
      md.append("\n### ").append(run.model()).append(" · ").append(run.id());
      md.append(" · repetition ").append(run.repetition()).append("\n\n");
      md.append("- Question: ").append(byId.get(run.id()).question()).append('\n');
      md.append("- Reason: ").append(run.reason()).append('\n');
      if (!run.assumptions().isEmpty()) {
        md.append("- Assumptions: ").append(String.join("; ", run.assumptions())).append('\n');
      }
      if (run.expectedRows() != null) {
        md.append("- Expected: `").append(rows(run.expectedRows())).append("`\n");
      }
      if (run.rows() != null) {
        md.append("- Got: `").append(rows(run.rows())).append("`\n");
      }
      if (run.answer() != null) {
        md.append("- Answer: ").append(Grader.abbreviate(run.answer())).append('\n');
      }
      if (run.sql() != null) {
        md.append("\n```sql\n").append(run.sql().strip()).append("\n```\n");
      }
    }
  }

  private static String rows(List<List<Object>> rows) {
    return rows.stream()
        .map(row -> row.stream().map(String::valueOf).collect(Collectors.joining(", ", "(", ")")))
        .collect(Collectors.joining(" "))
        .replace('`', '\'');
  }

  private static String money(BigDecimal usd) {
    return usd.setScale(4, RoundingMode.HALF_UP).toPlainString();
  }

  private static String seconds(long millis) {
    return String.format(US, "%.1f s", millis / 1000.0);
  }
}
