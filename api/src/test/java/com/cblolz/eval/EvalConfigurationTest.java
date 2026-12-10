package com.cblolz.eval;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.cblolz.analyst.AnalystException;
import com.cblolz.analyst.AnalystException.Kind;
import com.cblolz.analyst.LlmProperties;
import com.cblolz.analyst.LlmProperties.Thinking;
import com.cblolz.query.QueryEngine;
import com.cblolz.query.QueryProperties;
import com.cblolz.query.ReadOnlyDatabase;
import com.cblolz.query.SqlValidator;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The eval command: filters, one analyst per model with reasoning off, report and minimum. */
class EvalConfigurationTest {

  private static ReadOnlyDatabase database;
  private static QueryEngine engine;

  private final List<LlmProperties> clients = new ArrayList<>();
  private final ByteArrayOutputStream out = new ByteArrayOutputStream();

  @TempDir Path dir;
  private Path dataset;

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

  @BeforeEach
  void writeDataset() throws Exception {
    dataset = dir.resolve("dataset.yaml");
    Files.writeString(dataset, EvalRunnerTest.DATASET);
  }

  private EvalProperties properties(
      List<String> models, List<String> subsets, List<String> ids, Double minAccuracy) {
    return properties(models, subsets, ids, minAccuracy, "1");
  }

  private EvalProperties properties(
      List<String> models,
      List<String> subsets,
      List<String> ids,
      Double minAccuracy,
      String budgetUsd) {
    return new EvalProperties(
        dataset,
        models,
        1,
        subsets,
        List.of(),
        ids,
        new BigDecimal(budgetUsd),
        dir.resolve("report"),
        Duration.ZERO,
        minAccuracy,
        null);
  }

  private EvalReport run(EvalProperties eval) throws Exception {
    return EvalConfiguration.run(
        eval,
        EvalTestSupport.llm("model-a"),
        engine,
        new ObjectMapper(),
        properties -> {
          clients.add(properties);
          return EvalRunnerTest.scripted();
        },
        new PrintStream(out, true, StandardCharsets.UTF_8));
  }

  @Test
  void comparesTheModelsWithReasoningOffAndWritesTheReport() throws Exception {
    EvalReport report = run(properties(List.of("model-a", "model-b"), List.of(), List.of(), null));

    assertThat(clients).extracting(LlmProperties::model).containsExactly("model-a", "model-b");
    assertThat(clients).extracting(LlmProperties::thinking).containsOnly(Thinking.OFF);
    assertThat(report.models()).containsExactly("model-a", "model-b");
    assertThat(report.runs()).hasSize(12);
    String printed = out.toString(StandardCharsets.UTF_8);
    assertThat(printed).contains("EVAL_SUMMARY model=model-a", "EVAL_SUMMARY model=model-b");
    assertThat(printed).contains("EVAL_REPORT " + dir.resolve("report"));
    try (var folders = Files.list(dir.resolve("report"))) {
      assertThat(folders.findFirst().orElseThrow().resolve("report.md")).exists();
    }
  }

  /** Runs with llm.model-priority = model-a, model-b; the models in down fail as unavailable. */
  private EvalReport runWithPriority(EvalProperties eval, Set<String> down, Kind failure)
      throws Exception {
    return EvalConfiguration.run(
        eval,
        EvalTestSupport.llm("", List.of("model-a", "model-b")),
        engine,
        new ObjectMapper(),
        properties -> {
          clients.add(properties);
          if (down.contains(properties.model())) {
            return (messages, mode) -> {
              throw new AnalystException(failure, "HTTP 503 from the LLM");
            };
          }
          return EvalRunnerTest.scripted();
        },
        new PrintStream(out, true, StandardCharsets.UTF_8));
  }

  @Test
  void withoutModelsTheRunMeasuresTheFirstAvailableModelOfThePriority() throws Exception {
    EvalReport report =
        runWithPriority(
            properties(List.of(), List.of("dev"), List.of(), null),
            Set.of("model-a"),
            Kind.LLM_UNAVAILABLE);

    assertThat(report.models()).containsExactly("model-b");
    assertThat(out.toString(StandardCharsets.UTF_8))
        .contains("EVAL_MODEL model=model-b unavailable=model-a");
  }

  @Test
  void whenNoModelIsAvailableNothingIsMeasuredAndTheRunFails() {
    assertThatThrownBy(() ->
            runWithPriority(
                properties(List.of(), List.of("dev"), List.of(), null),
                Set.of("model-a", "model-b"),
                Kind.LLM_UNAVAILABLE))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("No model of llm.model-priority is available")
        .hasMessageContaining("model-a, model-b");
  }

  @Test
  void aWrongKeyKeepsTheFirstModelAndTheListedModelsAreNeverProbed() throws Exception {
    EvalReport keyless =
        runWithPriority(
            properties(List.of(), List.of("dev"), List.of(), null),
            Set.of("model-a"),
            Kind.LLM_MISCONFIGURED);
    assertThat(keyless.models()).containsExactly("model-a");

    clients.clear();
    out.reset();
    EvalReport listed =
        runWithPriority(
            properties(List.of("model-a"), List.of("dev"), List.of(), null),
            Set.of(),
            Kind.LLM_UNAVAILABLE);
    assertThat(listed.models()).containsExactly("model-a");
    assertThat(clients).hasSize(1);
    assertThat(out.toString(StandardCharsets.UTF_8)).doesNotContain("EVAL_MODEL");
  }

  @Test
  void usesTheConfiguredModelAndTheFilters() throws Exception {
    EvalReport report = run(properties(List.of(), List.of("dev"), List.of(), null));

    assertThat(report.models()).containsExactly("model-a");
    assertThat(report.items()).extracting(EvalItem::id).containsExactly("jogos", "vazar");

    EvalReport one = run(properties(List.of(), List.of(), List.of("mvp"), null));
    assertThat(one.items()).extracting(EvalItem::id).containsExactly("mvp");
  }

  @Test
  void failsBelowTheMinimumAccuracyOrWhenNothingMatches() {
    assertThatCode(() -> run(properties(List.of(), List.of(), List.of("jogos"), 0.9)))
        .doesNotThrowAnyException();

    assertThatThrownBy(() -> run(properties(List.of(), List.of(), List.of("jogos-errado"), 0.9)))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("Below eval.min-accuracy 0.9")
        .hasMessageContaining("model-a");
    assertThatThrownBy(() -> run(properties(List.of(), List.of("nenhum"), List.of(), null)))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("No eval item");
  }

  @Test
  void aPartialRunFailsTheMinimumEvenWhenTheAskedQuestionsPass() throws Exception {
    // The budget pays for the first question only: the second is skipped.
    EvalProperties partial =
        properties(List.of(), List.of(), List.of("jogos", "mvp"), null, "0.0015");
    EvalReport report = run(partial);
    assertThat(report.stoppedBecause()).isNotNull();
    assertThat(report.summaries().get(0).accuracy().share()).isEqualTo(1.0);

    assertThatThrownBy(
            () -> run(properties(List.of(), List.of(), List.of("jogos", "mvp"), 0.5, "0.0015")))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("stopped before the end")
        .hasMessageContaining("BUDGET_EXCEEDED");
  }

  @Test
  void validatesItsSettings() {
    assertThatThrownBy(
            () -> new EvalProperties(null, null, 0, null, null, null, null, null, null, null, null))
        .hasMessageContaining("eval.repeat");
    assertThatThrownBy(
            () -> new EvalProperties(null, null, 1, null, null, null, null, null, null, 1.5, null))
        .hasMessageContaining("eval.min-accuracy");
    EvalProperties defaults =
        new EvalProperties(null, null, 1, null, null, null, null, null, null, null, null);
    assertThat(defaults.dataset()).isEqualTo(Path.of("evals/dataset.yaml"));
    assertThat(defaults.outputDir()).isEqualTo(Path.of("evals/report"));
    assertThat(defaults.budgetUsd()).isEqualByComparingTo("0.10");
    assertThat(defaults.models()).isEmpty();
    assertThat(defaults.minCallInterval()).isEqualTo(Duration.ofMillis(1500));
  }
}
