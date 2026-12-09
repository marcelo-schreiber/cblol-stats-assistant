package com.cblolz.eval;

import java.math.BigDecimal;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * The eval command (profile {@code eval}). Set in application-eval.yml or on the command line
 * ({@code --eval.models=a,b --eval.repeat=2}).
 *
 * @param dataset evals/dataset.yaml
 * @param models models of {@code llm.models} to compare; empty means {@code llm.model}
 * @param repeat times each item is asked to each model
 * @param subsets only these subsets (dev, teste); empty means all
 * @param categories only these categories; empty means all
 * @param ids only these items; empty means all
 * @param budgetUsd estimated spending of the whole run; past it, the remaining questions are not
 *     asked
 * @param outputDir where each run writes its folder with report.json and report.md
 * @param minCallInterval time between the starts of two LLM calls, for all models together (the
 *     provider limits requests per account)
 * @param minAccuracy every model must reach this accuracy (0 to 1), or the command fails; null
 *     means no minimum
 */
@ConfigurationProperties(prefix = "eval")
public record EvalProperties(
    Path dataset,
    List<String> models,
    int repeat,
    List<String> subsets,
    List<String> categories,
    List<String> ids,
    BigDecimal budgetUsd,
    Path outputDir,
    Duration minCallInterval,
    Double minAccuracy) {

  public EvalProperties {
    dataset = dataset == null ? Path.of("evals/dataset.yaml") : dataset;
    models = models == null ? List.of() : List.copyOf(models);
    subsets = subsets == null ? List.of() : List.copyOf(subsets);
    categories = categories == null ? List.of() : List.copyOf(categories);
    ids = ids == null ? List.of() : List.copyOf(ids);
    budgetUsd = budgetUsd == null ? new BigDecimal("0.10") : budgetUsd;
    outputDir = outputDir == null ? Path.of("evals/report") : outputDir;
    minCallInterval = minCallInterval == null ? Duration.ofMillis(1500) : minCallInterval;
    if (repeat < 1) {
      throw new IllegalArgumentException("eval.repeat must be at least 1");
    }
    if (minAccuracy != null && (minAccuracy < 0 || minAccuracy > 1)) {
      throw new IllegalArgumentException("eval.min-accuracy must be between 0 and 1");
    }
  }
}
