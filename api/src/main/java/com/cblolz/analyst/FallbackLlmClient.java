package com.cblolz.analyst;

import com.cblolz.analyst.AnalystException.Kind;
import java.math.BigDecimal;
import java.util.List;
import java.util.Objects;
import java.util.function.Function;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The app's models in order of priority ({@link LlmProperties#modelChain()}, from
 * llm.model-priority): a call goes to the next model only when the provider fails for this one
 * ({@link Kind#LLM_UNAVAILABLE}: 5xx or 429 after the retries, time-out, connection error), as when
 * it answered "The model service is temporarily unavailable" for one model only (2026-12-10). A
 * wrong key or no credit is the account's, the same for every model, so it stops at once. Each
 * model's client prices its own tokens, so the cost stays right. Only the app uses it: the evals
 * measure each model alone.
 */
final class FallbackLlmClient implements LlmClient {

  private static final Logger log = LoggerFactory.getLogger(FallbackLlmClient.class);

  /** One model and the client that calls it. */
  record Model(String name, LlmClient client) {
    Model {
      Objects.requireNonNull(name, "name");
      Objects.requireNonNull(client, "client");
    }
  }

  private final List<Model> models;

  FallbackLlmClient(List<Model> models) {
    if (models.isEmpty()) {
      throw new IllegalArgumentException("at least one model");
    }
    this.models = List.copyOf(models);
  }

  /** One client per model of the chain, each with the same settings but its own model. */
  static FallbackLlmClient of(
      LlmProperties properties, Function<LlmProperties, LlmClient> clients) {
    return new FallbackLlmClient(
        properties.modelChain().stream()
            .map(name -> new Model(name, clients.apply(settingsFor(properties, name))))
            .toList());
  }

  private static LlmProperties settingsFor(LlmProperties properties, String model) {
    return model.equals(properties.model())
        ? properties
        : properties.withModel(model, properties.thinking());
  }

  /** The models in the order they are tried. */
  List<String> modelNames() {
    return models.stream().map(Model::name).toList();
  }

  @Override
  public LlmReply complete(List<Message> messages, Mode mode) {
    AnalystException unavailable = null;
    // What the failed attempts may have cost: charged to the reply, or to the final failure.
    BigDecimal failedCost = BigDecimal.ZERO;
    for (Model model : models) {
      if (unavailable != null) {
        log.warn("Trying LLM model {} ({} mode)", model.name(), mode);
      }
      try {
        return model.client().complete(messages, mode).withExtraCost(failedCost);
      } catch (AnalystException e) {
        failedCost = failedCost.add(e.costUsd());
        if (e.kind() != Kind.LLM_UNAVAILABLE) {
          throw e.withCostUsd(failedCost);
        }
        log.warn("LLM model {} unavailable: {}", model.name(), e.getMessage());
        unavailable = e;
      }
    }
    throw unavailable.withCostUsd(failedCost);
  }
}
