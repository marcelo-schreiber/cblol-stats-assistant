package com.cblolz.analyst;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.cblolz.analyst.AnalystException.Kind;
import com.cblolz.analyst.LlmClient.Message;
import com.cblolz.analyst.LlmClient.Mode;
import com.cblolz.analyst.LlmProperties.Thinking;
import com.fasterxml.jackson.databind.JsonNode;
import java.math.BigDecimal;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/** What goes on the wire to the provider for each model profile, and how replies are read. */
class SpringAiLlmClientTest {

  private static final List<Message> MESSAGES =
      List.of(Message.system("sistema"), Message.user("pergunta"));

  private final FakeLlmServer server;

  SpringAiLlmClientTest() throws Exception {
    server = new FakeLlmServer();
  }

  @AfterEach
  void stop() {
    server.close();
  }

  private SpringAiLlmClient client(String model, Thinking thinking) {
    return new SpringAiLlmClient(LlmTestSupport.properties(server.baseUrl(), model, thinking));
  }

  private JsonNode sent(String model, Thinking thinking, Mode mode) {
    client(model, thinking).complete(MESSAGES, mode);
    return server.requests().getLast().body();
  }

  @Test
  void sqlCallsAskForTheJsonSchemaWithReasoningOffByDefault() {
    JsonNode body = sent("qwen3-7-flash", Thinking.OFF, Mode.SQL);

    assertThat(body.path("model").asText()).isEqualTo("qwen3-7-flash");
    assertThat(body.path("max_tokens").asInt()).isEqualTo(1024);
    assertThat(body.path("seed").asInt()).isEqualTo(7);
    // extraBody reaches the request root: this is what turns Qwen's reasoning off.
    assertThat(body.path("enable_thinking").isBoolean()).isTrue();
    assertThat(body.path("enable_thinking").asBoolean()).isFalse();
    assertThat(body.has("thinking_budget")).isFalse();
    assertThat(body.path("response_format").path("type").asText()).isEqualTo("json_schema");
    JsonNode schema = body.path("response_format").path("json_schema");
    assertThat(schema.path("strict").asBoolean()).isTrue();
    assertThat(schema.toString()).contains("cannot_answer", "assumptions");
    assertThat(body.path("messages")).hasSize(2);
    assertThat(body.path("messages").get(0).path("role").asText()).isEqualTo("system");
    assertThat(server.requests().getLast().authorization()).isEqualTo("Bearer sk-test-key");
  }

  @Test
  void reasoningOnIsLimitedAsEachModelAllows() {
    JsonNode budget = sent("qwen3-7-flash", Thinking.ON, Mode.SQL);
    assertThat(budget.path("enable_thinking").asBoolean()).isTrue();
    assertThat(budget.path("thinking_budget").asInt()).isEqualTo(1024);
    assertThat(budget.has("reasoning_effort")).isFalse();

    JsonNode effort = sent("qwen3-6-35b-a3b", Thinking.ON, Mode.SQL);
    assertThat(effort.path("enable_thinking").asBoolean()).isTrue();
    assertThat(effort.path("reasoning_effort").asText()).isEqualTo("low");
    assertThat(effort.has("thinking_budget")).isFalse();

    JsonNode none = sent("glm-4-7-flash", Thinking.ON, Mode.SQL);
    assertThat(none.path("enable_thinking").asBoolean()).isTrue();
    assertThat(none.has("thinking_budget") || none.has("reasoning_effort")).isFalse();
  }

  /**
   * A6: the body is built from a fixed list of parameters, for every model and mode. No tools, no
   * web search (tool_web_search, web_search_linkup: paid per call), nothing chosen by the user or
   * the model; the model is the configured one.
   */
  @Test
  void theBodyHoldsOnlyTheFixedParameters() {
    Set<String> allowed =
        Set.of(
            "model",
            "messages",
            "max_tokens",
            "temperature",
            "seed",
            "stream",
            "response_format",
            "enable_thinking",
            "thinking_budget",
            "reasoning_effort");
    for (String model : LlmTestSupport.MODELS.keySet()) {
      for (Thinking thinking : Thinking.values()) {
        for (Mode mode : Mode.values()) {
          JsonNode body = sent(model, thinking, mode);
          List<String> keys = new ArrayList<>();
          body.fieldNames().forEachRemaining(keys::add);
          assertThat(allowed).as("%s %s %s: %s", model, thinking, mode, keys).containsAll(keys);
          assertThat(body.path("model").asText()).isEqualTo(model);
          assertThat(body.toString())
              .doesNotContainIgnoringCase("search")
              .doesNotContain("tool", "plugin", "function");
          assertThat(body.path("stream").asBoolean(false)).isFalse();
          assertThat(body.path("max_tokens").asInt())
              .isEqualTo(mode == Mode.ANSWER ? 2048 : 1024 + (thinking == Thinking.ON ? 1024 : 0));
          assertThat(body.path("messages")).hasSize(2);
        }
      }
    }
  }

  @Test
  void jsonModeModelsGetAJsonObjectFormat() {
    JsonNode body = sent("glm-4-7-flash", Thinking.OFF, Mode.SQL);

    assertThat(body.path("response_format").path("type").asText()).isEqualTo("json_object");
    assertThat(body.path("response_format").has("json_schema")).isFalse();
  }

  @Test
  void theAnswerIsATextOrAListAndNeverReasons() {
    JsonNode body = sent("qwen3-7-flash", Thinking.ON, Mode.ANSWER);

    JsonNode schema = body.path("response_format").path("json_schema");
    assertThat(schema.path("name").asText()).isEqualTo("answer");
    assertThat(schema.path("strict").asBoolean()).isTrue();
    assertThat(schema.toString()).contains("items", "label", "value");
    assertThat(body.path("enable_thinking").asBoolean()).isFalse();
    assertThat(body.has("thinking_budget")).isFalse();
  }

  @Test
  void readsTheContentTokensAndEstimatesTheCost() {
    server.then(
        new FakeLlmServer.Response(
            200, FakeLlmServer.completion("{\"sql\":\"SELECT 1\"}", 10_000, 8_000, 500, 200), 0));

    LlmReply reply = client("qwen3-7-flash", Thinking.OFF).complete(MESSAGES, Mode.SQL);

    assertThat(reply.content()).isEqualTo("{\"sql\":\"SELECT 1\"}");
    assertThat(reply.promptTokens()).isEqualTo(10_000);
    assertThat(reply.cachedTokens()).isEqualTo(8_000);
    assertThat(reply.completionTokens()).isEqualTo(500);
    assertThat(reply.reasoningTokens()).isEqualTo(200);
    // 2,000 fresh x 0.03 + 8,000 cached x 0.006 + 500 out x 0.13, per million.
    assertThat(reply.costUsd()).isEqualByComparingTo(new BigDecimal("0.0001730"));
    assertThat(reply.millis()).isNotNegative();
  }

  @Test
  void rateLimitsAndServerErrorsAreRetriedAFewTimes() {
    server.thenStatus(429).thenStatus(503).thenContent("ok");

    assertThat(client("qwen3-7-flash", Thinking.OFF).complete(MESSAGES, Mode.ANSWER).content())
        .isEqualTo("ok");
    assertThat(server.requests()).hasSize(3);
  }

  @Test
  void giveUpAfterTheRetries() {
    server.thenStatus(429).thenStatus(429).thenStatus(429).thenContent("late");

    assertThatThrownBy(() -> client("qwen3-7-flash", Thinking.OFF).complete(MESSAGES, Mode.SQL))
        .isInstanceOfSatisfying(
            AnalystException.class, e -> assertThat(e.kind()).isEqualTo(Kind.LLM_UNAVAILABLE));
    assertThat(server.requests()).hasSize(3);
  }

  @Test
  void noCreditAndBadKeysStopAtOnce() {
    server.thenStatus(402);
    assertThatThrownBy(() -> client("qwen3-7-flash", Thinking.OFF).complete(MESSAGES, Mode.SQL))
        .isInstanceOfSatisfying(
            AnalystException.class,
            e -> {
              assertThat(e.kind()).isEqualTo(Kind.LLM_OUT_OF_CREDIT);
              assertThat(e.userMessage()).contains("crédito");
              assertThat(e.getMessage()).contains("402").doesNotContain("sk-test-key");
            });

    server.thenStatus(401);
    assertThatThrownBy(() -> client("qwen3-7-flash", Thinking.OFF).complete(MESSAGES, Mode.SQL))
        .isInstanceOfSatisfying(
            AnalystException.class, e -> assertThat(e.kind()).isEqualTo(Kind.LLM_MISCONFIGURED));
    assertThat(server.requests()).hasSize(2);
  }

  @Test
  void aSlowProviderTimesOut() {
    server.then(new FakeLlmServer.Response(200, FakeLlmServer.completion("x", 1, 0, 1, 0), 3000));
    SpringAiLlmClient client =
        new SpringAiLlmClient(
            LlmTestSupport.properties(
                server.baseUrl(),
                "sk-test-key",
                "qwen3-7-flash",
                Thinking.OFF,
                Duration.ofMillis(300),
                "0.11"));

    assertThatThrownBy(() -> client.complete(MESSAGES, Mode.ANSWER))
        .isInstanceOfSatisfying(
            AnalystException.class, e -> assertThat(e.kind()).isEqualTo(Kind.LLM_UNAVAILABLE));
  }

  @Test
  void withoutAKeyNothingIsSent() {
    SpringAiLlmClient client =
        new SpringAiLlmClient(
            LlmTestSupport.properties(
                server.baseUrl(), " ", "qwen3-7-flash", Thinking.OFF, Duration.ofSeconds(1), "1"));

    assertThatThrownBy(() -> client.complete(MESSAGES, Mode.SQL))
        .isInstanceOfSatisfying(
            AnalystException.class, e -> assertThat(e.kind()).isEqualTo(Kind.LLM_MISCONFIGURED));
    assertThat(server.requests()).isEmpty();
  }

  @Test
  void theKeyNeverShowsInTheSettings() {
    assertThat(LlmTestSupport.properties(server.baseUrl(), "glm-4-7-flash", Thinking.OFF))
        .asString()
        .doesNotContain("sk-test-key")
        .contains("****");
  }
}
