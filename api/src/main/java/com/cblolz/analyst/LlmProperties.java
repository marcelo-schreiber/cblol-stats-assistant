package com.cblolz.analyst;

import java.math.BigDecimal;
import java.math.MathContext;
import java.time.Duration;
import java.util.LinkedHashSet;
import java.util.List;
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
 * @param model the model a call goes to first, one of {@code models}; empty means the first of
 *     {@code modelPriority}. The ask command and the evals set it to try one model.
 * @param modelPriority the app's models in order of priority: the first answers, and each next one
 *     only when the provider fails for the one before (see {@link FallbackLlmClient}); empty means
 *     {@code model} alone
 * @param thinking whether the model reasons before writing the SQL (the answer never does)
 * @param reasoningEffort reasoning_effort when a model limits reasoning by effort
 * @param thinkingBudget thinking_budget when a model limits reasoning by tokens
 * @param sqlMaxTokens output tokens of a SQL call (JSON with the SQL and the assumptions); with
 *     reasoning on, {@code thinkingBudget} more
 * @param answerMaxTokens output tokens of the call that writes the answer
 * @param temperature sampling temperature
 * @param seed sampling seed, or null
 * @param callTimeout one LLM call
 * @param questionTimeout one question, everything included
 * @param answerReserve time kept for the answer call: a SQL call never eats into it, and a new SQL
 *     attempt only starts while more than this is left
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
    List<String> modelPriority,
    Thinking thinking,
    String reasoningEffort,
    int thinkingBudget,
    int sqlMaxTokens,
    int answerMaxTokens,
    double temperature,
    Integer seed,
    Duration callTimeout,
    Duration questionTimeout,
    Duration answerReserve,
    int maxSqlAttempts,
    int maxLlmCalls,
    int maxQuestionLength,
    BigDecimal dailyBudgetUsd,
    int rateLimitRetries,
    Duration retryBackoff,
    Map<String, ModelProfile> models) {

  /** Characters per prompt token assumed for a worst case (real tokenizers give 3 to 4 on text). */
  static final int CHARS_PER_TOKEN_FLOOR = 2;

  /** Tokens the provider adds around the messages (roles, separators), generously. */
  static final int PROMPT_OVERHEAD_TOKENS = 64;

  private static final BigDecimal MILLION = BigDecimal.valueOf(1_000_000);

  public LlmProperties {
    Objects.requireNonNull(baseUrl, "llm.base-url");
    Objects.requireNonNull(thinking, "llm.thinking");
    Objects.requireNonNull(callTimeout, "llm.call-timeout");
    Objects.requireNonNull(questionTimeout, "llm.question-timeout");
    Objects.requireNonNull(answerReserve, "llm.answer-reserve");
    Objects.requireNonNull(dailyBudgetUsd, "llm.daily-budget-usd");
    Objects.requireNonNull(retryBackoff, "llm.retry-backoff");
    apiKey = apiKey == null ? "" : apiKey.strip();
    models = Map.copyOf(Objects.requireNonNull(models, "llm.models"));
    modelPriority = distinctNames(modelPriority);
    model = model == null ? "" : model.strip();
    if (model.isEmpty()) {
      if (modelPriority.isEmpty()) {
        throw new IllegalArgumentException("llm.model or llm.model-priority must name a model");
      }
      model = modelPriority.getFirst();
    }
    requireProfile(models, "llm.model", model);
    for (String name : modelPriority) {
      requireProfile(models, "llm.model-priority", name);
    }
    if (maxSqlAttempts < 1
        || maxLlmCalls <= maxSqlAttempts
        || sqlMaxTokens < 1
        || answerMaxTokens < 1
        || answerReserve.isNegative()
        || answerReserve.compareTo(questionTimeout) >= 0
        || maxQuestionLength < 1
        || rateLimitRetries < 0) {
      throw new IllegalArgumentException(
          "llm limits must be positive, with max-llm-calls above max-sql-attempts and"
              + " answer-reserve below question-timeout");
    }
  }

  /**
   * The models a call is tried on, in order: {@code model}, then the rest of {@code modelPriority}.
   * With the defaults, exactly {@code modelPriority}.
   */
  public List<String> modelChain() {
    LinkedHashSet<String> chain = new LinkedHashSet<>();
    chain.add(model);
    chain.addAll(modelPriority);
    return List.copyOf(chain);
  }

  /** The same settings for another model of {@code models}. */
  public LlmProperties withModel(String otherModel, Thinking otherThinking) {
    return new LlmProperties(
        baseUrl,
        apiKey,
        otherModel,
        modelPriority,
        otherThinking,
        reasoningEffort,
        thinkingBudget,
        sqlMaxTokens,
        answerMaxTokens,
        temperature,
        seed,
        callTimeout,
        questionTimeout,
        answerReserve,
        maxSqlAttempts,
        maxLlmCalls,
        maxQuestionLength,
        dailyBudgetUsd,
        rateLimitRetries,
        retryBackoff,
        models);
  }

  /** The same settings with {@code model} alone: no fallback chain. */
  public LlmProperties alone() {
    return new LlmProperties(
        baseUrl,
        apiKey,
        model,
        List.of(),
        thinking,
        reasoningEffort,
        thinkingBudget,
        sqlMaxTokens,
        answerMaxTokens,
        temperature,
        seed,
        callTimeout,
        questionTimeout,
        answerReserve,
        maxSqlAttempts,
        maxLlmCalls,
        maxQuestionLength,
        dailyBudgetUsd,
        rateLimitRetries,
        retryBackoff,
        models);
  }

  /** Stripped, without blanks or repeats, in order. */
  private static List<String> distinctNames(List<String> names) {
    if (names == null) {
      return List.of();
    }
    LinkedHashSet<String> distinct = new LinkedHashSet<>();
    for (String name : names) {
      if (name != null && !name.isBlank()) {
        distinct.add(name.strip());
      }
    }
    return List.copyOf(distinct);
  }

  private static void requireProfile(Map<String, ModelProfile> models, String key, String name) {
    if (!models.containsKey(name)) {
      throw new IllegalArgumentException(
          key + " " + name + " has no profile in llm.models (known: " + models.keySet() + ")");
    }
  }

  /** Output tokens a call may use: the SQL (plus the thinking budget when on) or the answer. */
  public int maxOutputTokens(LlmClient.Mode mode) {
    return mode == LlmClient.Mode.SQL
        ? sqlMaxTokens + (thinking == Thinking.ON ? thinkingBudget : 0)
        : answerMaxTokens;
  }

  /**
   * The most one call of {@code model} with this prompt may cost: every prompt token uncached and
   * every output token used. Prompt tokens are taken as one per {@link #CHARS_PER_TOKEN_FLOOR}
   * characters, fewer characters per token than any tokenizer gives for Portuguese text and SQL.
   */
  public BigDecimal worstCaseCostUsd(String model, int promptChars, LlmClient.Mode mode) {
    ModelProfile profile = models.get(model);
    if (profile == null) {
      throw new IllegalArgumentException("No profile for " + model);
    }
    long promptTokens = PROMPT_OVERHEAD_TOKENS + promptChars / CHARS_PER_TOKEN_FLOOR + 1;
    return profile
        .inputPrice()
        .multiply(BigDecimal.valueOf(promptTokens))
        .add(profile.outputPrice().multiply(BigDecimal.valueOf(maxOutputTokens(mode))))
        .divide(MILLION, MathContext.DECIMAL64);
  }

  /**
   * The most one call may cost over the whole model chain: each model may be tried in turn (the
   * next only after the one before failed, maybe after the provider billed it).
   */
  public BigDecimal worstCaseCostUsd(int promptChars, LlmClient.Mode mode) {
    BigDecimal total = BigDecimal.ZERO;
    for (String name : modelChain()) {
      total = total.add(worstCaseCostUsd(name, promptChars, mode));
    }
    return total;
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
    return "LlmProperties[baseUrl=%s, apiKey=%s, model=%s, modelPriority=%s, thinking=%s]"
        .formatted(baseUrl, configured() ? "****" : "(none)", model, modelPriority, thinking);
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
