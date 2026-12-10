package com.cblolz.analyst;

import com.cblolz.analyst.AnalystException.Kind;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.function.Function;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The app's models in order (llm.model, then llm.fallback-models): a call goes to the next one only
 * when the provider fails for this model (LLM_UNAVAILABLE: 5xx or 429 after the retries, time-out,
 * connection error), as when it answered "The model service is temporarily unavailable" for one
 * model only (2026-12-10). A wrong key or no credit is the account's, the same for every model, so
 * it stops at once. Each model's client prices its own tokens, so the cost stays right. Only the
 * app uses it: the evals measure each model alone.
 */
final class FallbackLlmClient implements LlmClient {

  private static final Logger log = LoggerFactory.getLogger(FallbackLlmClient.class);

  /** One client and the model it calls. */
  record Model(String name, LlmClient client) {
    Model {
      Objects.requireNonNull(name, "name");
      Objects.requireNonNull(client, "client");
    }
  }

  private final List<Model> models;

  /**
   * The configured model first, then each fallback once (the configured one and repeats skipped).
   *
   * @throws IllegalArgumentException if a fallback has no profile in llm.models (the app does not
   *     start)
   */
  static FallbackLlmClient of(
      LlmProperties properties,
      List<String> fallbackModels,
      Function<LlmProperties, LlmClient> clients) {
    LinkedHashSet<String> names = new LinkedHashSet<>();
    names.add(properties.model());
    for (String name : fallbackModels) {
      String model = name.strip();
      if (model.isEmpty()) {
        continue;
      }
      if (!properties.models().containsKey(model)) {
        throw new IllegalArgumentException(
            "llm.fallback-models: "
                + model
                + " has no profile in llm.models (known: "
                + properties.models().keySet()
                + ")");
      }
      names.add(model);
    }
    List<Model> models = new ArrayList<>();
    for (String name : names) {
      LlmProperties settings =
          name.equals(properties.model())
              ? properties
              : properties.withModel(name, properties.thinking());
      models.add(new Model(name, clients.apply(settings)));
    }
    return new FallbackLlmClient(models);
  }

  /** The models in the order they are tried. */
  List<String> modelNames() {
    return models.stream().map(Model::name).toList();
  }

  FallbackLlmClient(List<Model> models) {
    if (models.isEmpty()) {
      throw new IllegalArgumentException("at least one model");
    }
    this.models = List.copyOf(models);
  }

  @Override
  public LlmReply complete(List<Message> messages, Mode mode) {
    AnalystException last = null;
    for (int i = 0; i < models.size(); i++) {
      Model model = models.get(i);
      try {
        LlmReply reply = model.client().complete(messages, mode);
        if (i > 0) {
          log.warn("LLM answered by fallback model {} ({} mode)", model.name(), mode);
        }
        return reply;
      } catch (AnalystException e) {
        if (e.kind() != Kind.LLM_UNAVAILABLE) {
          throw e;
        }
        last = e;
        if (i + 1 < models.size()) {
          log.warn(
              "LLM model {} unavailable, trying {}: {}",
              model.name(),
              models.get(i + 1).name(),
              e.getMessage());
        }
      }
    }
    throw last;
  }
}
