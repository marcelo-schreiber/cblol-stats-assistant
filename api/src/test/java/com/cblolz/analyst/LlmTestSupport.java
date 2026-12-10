package com.cblolz.analyst;

import com.cblolz.analyst.LlmProperties.ModelProfile;
import com.cblolz.analyst.LlmProperties.StructuredOutput;
import com.cblolz.analyst.LlmProperties.Thinking;
import com.cblolz.analyst.LlmProperties.ThinkingLimit;
import java.math.BigDecimal;
import java.time.Duration;
import java.util.List;
import java.util.Map;

/** LLM settings as in application.yml, with knobs for each test. */
final class LlmTestSupport {

  private LlmTestSupport() {}

  static final Map<String, ModelProfile> MODELS =
      Map.of(
          "qwen3-7-flash",
          profile(StructuredOutput.JSON_SCHEMA, ThinkingLimit.BUDGET, "0.03", "0.13", "0.006"),
          "qwen3-6-35b-a3b",
          profile(StructuredOutput.JSON_SCHEMA, ThinkingLimit.EFFORT, "0.07", "0.42", "0.035"),
          "glm-4-7-flash",
          profile(StructuredOutput.JSON_OBJECT, ThinkingLimit.NONE, "0", "0", "0"));

  static ModelProfile profile(
      StructuredOutput output, ThinkingLimit limit, String in, String out, String cached) {
    return new ModelProfile(
        output, limit, new BigDecimal(in), new BigDecimal(out), new BigDecimal(cached));
  }

  static LlmProperties properties(String baseUrl, String model, Thinking thinking) {
    return properties(baseUrl, "sk-test-key", model, thinking, Duration.ofSeconds(5), "0.11");
  }

  static LlmProperties properties(
      String baseUrl,
      String apiKey,
      String model,
      Thinking thinking,
      Duration callTimeout,
      String dailyBudget) {
    return properties(
        baseUrl, apiKey, model, thinking, callTimeout, Duration.ofSeconds(60), dailyBudget);
  }

  static LlmProperties properties(
      String baseUrl,
      String apiKey,
      String model,
      Thinking thinking,
      Duration callTimeout,
      Duration questionTimeout,
      String dailyBudget) {
    return new LlmProperties(
        baseUrl,
        apiKey,
        model,
        List.of(),
        thinking,
        "low",
        1024,
        1024,
        2048,
        0.2,
        7,
        callTimeout,
        questionTimeout,
        Duration.ZERO,
        3,
        4,
        500,
        new BigDecimal(dailyBudget),
        2,
        Duration.ofMillis(10),
        MODELS);
  }

  /** The defaults of application.yml for the question's time: 60 s, 15 s kept for the answer. */
  static LlmProperties withAnswerReserve(Duration reserve) {
    LlmProperties p = properties("http://unused", "qwen3-7-flash", Thinking.OFF);
    return new LlmProperties(
        p.baseUrl(),
        p.apiKey(),
        p.model(),
        p.modelPriority(),
        p.thinking(),
        p.reasoningEffort(),
        p.thinkingBudget(),
        p.sqlMaxTokens(),
        p.answerMaxTokens(),
        p.temperature(),
        p.seed(),
        p.callTimeout(),
        Duration.ofSeconds(60),
        reserve,
        p.maxSqlAttempts(),
        p.maxLlmCalls(),
        p.maxQuestionLength(),
        p.dailyBudgetUsd(),
        p.rateLimitRetries(),
        p.retryBackoff(),
        p.models());
  }
}
