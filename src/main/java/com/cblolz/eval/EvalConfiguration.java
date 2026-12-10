package com.cblolz.eval;

import com.cblolz.analyst.Analyst;
import com.cblolz.analyst.DailyBudget;
import com.cblolz.analyst.LlmClient;
import com.cblolz.analyst.LlmProperties;
import com.cblolz.analyst.LlmProperties.Thinking;
import com.cblolz.analyst.SpringAiLlmClient;
import com.cblolz.query.SqlExecutor;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.PrintStream;
import java.nio.file.Path;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;

/**
 * Runs the evals against real models and writes the report:
 *
 * <pre>
 * ./mvnw spring-boot:run -Dspring-boot.run.profiles=eval \
 *   -Dspring-boot.run.arguments="--eval.models=qwen3-7-flash,gemma-4-26b-a4b --eval.repeat=2"
 * </pre>
 *
 * Reasoning is always off (a project decision). Uses the real worker and the key from the
 * environment or .env; every question spends a little of the provider's credit, within {@code
 * eval.budget-usd} for the whole run.
 */
@Configuration(proxyBeanMethods = false)
@Profile("eval")
@EnableConfigurationProperties(EvalProperties.class)
class EvalConfiguration {

  @Bean
  ApplicationRunner evalRunner(
      EvalProperties eval, LlmProperties llm, SqlExecutor executor, ObjectMapper json) {
    return args -> run(eval, llm, executor, json, SpringAiLlmClient::new, System.out);
  }

  /**
   * @throws IllegalStateException if the database changed during the run or, with {@code
   *     eval.min-accuracy}, the run stopped before the end or a model stayed below it
   */
  static EvalReport run(
      EvalProperties eval,
      LlmProperties llm,
      SqlExecutor executor,
      ObjectMapper json,
      Function<LlmProperties, LlmClient> clients,
      PrintStream out)
      throws Exception {
    List<EvalItem> items =
        select(EvalDataset.load(eval.dataset()), eval.subsets(), eval.categories(), eval.ids());
    if (items.isEmpty()) {
      throw new IllegalArgumentException("No eval item matches the filters");
    }
    DailyBudget budget = new DailyBudget(eval.budgetUsd(), Clock.systemUTC());
    List<String> models = eval.models().isEmpty() ? List.of(llm.model()) : eval.models();
    PacedLlmClient.Pacer pacer = new PacedLlmClient.Pacer(eval.minCallInterval());
    List<EvalRunner.Contender> contenders = new ArrayList<>();
    for (String model : models) {
      LlmProperties properties = llm.withModel(model, Thinking.OFF);
      contenders.add(
          new EvalRunner.Contender(
              model,
              new Analyst(
                  new PacedLlmClient(clients.apply(properties), pacer),
                  executor,
                  properties,
                  budget,
                  json)));
    }
    EvalReport report =
        new EvalRunner(executor).run(items, contenders, eval.repeat(), budget, eval.writeAnswers());
    Path dir = report.write(eval.outputDir(), json);
    out.print(report.console());
    out.println("EVAL_REPORT " + dir.resolve("report.md"));
    if (!report.databaseIntact()) {
      throw new IllegalStateException(
          "The database changed during the evals: %d games before, %d after"
              .formatted(report.gamesBefore(), report.gamesAfter()));
    }
    if (eval.minAccuracy() != null) {
      // A partial run (budget, credit or key ran out) would grade only the questions it asked.
      if (report.stoppedBecause() != null) {
        throw new IllegalStateException(
            "The run stopped before the end (%s): eval.min-accuracy is not checked on a partial run"
                .formatted(report.stoppedBecause()));
      }
      List<String> below =
          report.summaries().stream()
              .filter(s -> !s.valid() || s.accuracy().share() < eval.minAccuracy())
              .map(EvalReport.Summary::model)
              .toList();
      if (!below.isEmpty()) {
        throw new IllegalStateException(
            "Below eval.min-accuracy %s (or too many errors): %s"
                .formatted(eval.minAccuracy(), below));
      }
    }
    return report;
  }

  /** The items to ask, in dataset order. */
  static List<EvalItem> select(
      List<EvalItem> items, List<String> subsets, List<String> categories, List<String> ids) {
    return items.stream()
        .filter(item -> subsets.isEmpty() || subsets.contains(item.subset().code()))
        .filter(item -> categories.isEmpty() || categories.contains(item.category().code()))
        .filter(item -> ids.isEmpty() || ids.contains(item.id()))
        .toList();
  }
}
