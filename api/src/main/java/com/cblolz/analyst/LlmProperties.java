package com.cblolz.analyst;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.Map;
import java.util.Objects;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * The LLM that writes the SQL and the answer, and the limits that keep it from running or spending
 * without end. Set in application.yml under {@code llm}; base URL, key and model come from
 * environment variables, so any OpenAI-compatible provider works.
 *
 * @param baseUrl the provider, without /v1 (e.g. https://api.empiriolabs.ai)
 * @param apiKey secret; empty means "not configured" (the app still starts)
 * @param model the id of the model, one of {@code models}
 * @param thinking whether the model reasons before writing the SQL (the answer never does)
 * @param reasoningEffort reasoning_effort when a model limits reasoning by effort
 * @param thinkingBudget thinking_budget when a model limits reasoning by tokens
 * @param maxTokens output tokens per call, reasoning included
 * @param temperature sampling temperature
 * @param seed sampling seed, or null
 * @param callTimeout one LLM call
 * @param questionTimeout one question, everything included
 * @param maxSqlAttempts SQL attempts per question (the first plus corrections)
 * @param maxLlmCalls LLM calls per question
 * @param maxQuestionLength characters of a question
 * @param dailyBudgetUsd estimated spending per UTC day, for all questions together
 * @param rateLimitRetries new attempts after HTTP 429 or 5xx
 * @param retryBackoff first wait before such a new attempt (doubles each time)
 * @param models what each model accepts and costs
 */
@ConfigurationProperties(prefix = "llm")
public record LlmProperties(
    String baseUrl,
    String apiKey,
    String model,
    Thinking thinking,
    String reasoningEffort,
    int thinkingBudget,
    int maxTokens,
    double temperature,
    Integer seed,
    Duration callTimeout,
    Duration questionTimeout,
    int maxSqlAttempts,
    int maxLlmCalls,
    int maxQuestionLength,
    BigDecimal dailyBudgetUsd,
    int rateLimitRetries,
    Duration retryBackoff,
    Map<String, ModelProfile> models) {

  public LlmProperties {
    Objects.requireNonNull(baseUrl, "llm.base-url");
    Objects.requireNonNull(model, "llm.model");
    Objects.requireNonNull(thinking, "llm.thinking");
    Objects.requireNonNull(callTimeout, "llm.call-timeout");
    Objects.requireNonNull(questionTimeout, "llm.question-timeout");
    Objects.requireNonNull(dailyBudgetUsd, "llm.daily-budget-usd");
    Objects.requireNonNull(retryBackoff, "llm.retry-backoff");
    apiKey = apiKey == null ? "" : apiKey.strip();
    models = Map.copyOf(Objects.requireNonNull(models, "llm.models"));
    if (!models.containsKey(model)) {
      throw new IllegalArgumentException(
          "llm.model " + model + " has no profile in llm.models (known: " + models.keySet() + ")");
    }
    if (maxSqlAttempts < 1
        || maxLlmCalls <= maxSqlAttempts
        || maxTokens < 1
        || maxQuestionLength < 1
        || rateLimitRetries < 0) {
      throw new IllegalArgumentException(
          "llm limits must be positive, with max-llm-calls above max-sql-attempts");
    }
  }

  /** The same settings for another model of {@code models}. */
  public LlmProperties withModel(String otherModel, Thinking otherThinking) {
    return new LlmProperties(
        baseUrl,
        apiKey,
        otherModel,
        otherThinking,
        reasoningEffort,
        thinkingBudget,
        maxTokens,
        temperature,
        seed,
        callTimeout,
        questionTimeout,
        maxSqlAttempts,
        maxLlmCalls,
        maxQuestionLength,
        dailyBudgetUsd,
        rateLimitRetries,
        retryBackoff,
        models);
  }

  /** The profile of the configured model. */
  public ModelProfile profile() {
    return models.get(model);
  }

  public boolean configured() {
    return !apiKey.isEmpty();
  }

  /** Never shows the key. */
  @Override
  public String toString() {
    return "LlmProperties[baseUrl=%s, apiKey=%s, model=%s, thinking=%s]"
        .formatted(baseUrl, configured() ? "****" : "(none)", model, thinking);
  }

  public enum Thinking {
    OFF,
    ON
  }

  /** How a model returns JSON. */
  public enum StructuredOutput {
    /** The provider enforces the exact shape. */
    JSON_SCHEMA,
    /** Any JSON object; the shape is described in the prompt. */
    JSON_OBJECT
  }

  /** How reasoning, when on, is kept short. All profiles turn it off with enable_thinking=false. */
  public enum ThinkingLimit {
    /** thinking_budget (tokens). */
    BUDGET,
    /** reasoning_effort. */
    EFFORT,
    /** The model has no limit to set. */
    NONE
  }

  /**
   * What one model accepts and costs (US$ per million tokens).
   *
   * @param cachedInputPrice prompt tokens served from the provider's cache
   */
  public record ModelProfile(
      StructuredOutput structuredOutput,
      ThinkingLimit thinkingLimit,
      BigDecimal inputPrice,
      BigDecimal outputPrice,
      BigDecimal cachedInputPrice) {

    public ModelProfile {
      Objects.requireNonNull(structuredOutput, "structured-output");
      Objects.requireNonNull(thinkingLimit, "thinking-limit");
      Objects.requireNonNull(inputPrice, "input-price");
      Objects.requireNonNull(outputPrice, "output-price");
      cachedInputPrice = cachedInputPrice == null ? inputPrice : cachedInputPrice;
    }
  }
}
