package com.cblolz.analyst;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.cblolz.analyst.AnalystException.Kind;
import com.cblolz.analyst.LlmClient.Message;
import com.cblolz.analyst.LlmClient.Mode;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** The app's model chain: the next model only when the provider fails for the one before. */
class FallbackLlmClientTest {

  private static final List<Message> MESSAGES = List.of(Message.user("Quantos jogos?"));

  /** What each failed call may have cost (a time-out the provider may have billed). */
  private static final BigDecimal FAILED_CALL_COST = new BigDecimal("0.25");

  private final List<String> called = new ArrayList<>();
  private final Map<String, Kind> failures = new HashMap<>();

  /** A client that fails with the kind set for its model, or answers with its model's name. */
  private LlmClient client(LlmProperties settings) {
    String model = settings.model();
    return (messages, mode) -> {
      called.add(model);
      Kind kind = failures.get(model);
      if (kind != null) {
        throw new AnalystException(kind, "read timed out").withCostUsd(FAILED_CALL_COST);
      }
      return new LlmReply(model, 10, 0, 5, 0, BigDecimal.ONE, 1, model);
    };
  }

  /** The app's chain, from application.yml (qwen4, then qwen3.7, then glm). */
  private FallbackLlmClient appChain() throws Exception {
    return FallbackLlmClient.of(LlmPropertiesTest.bind(Map.of()), this::client);
  }

  @Test
  void eachModelGetsItsOwnSettingsInThePriorityOrder() throws Exception {
    assertThat(appChain().modelNames())
        .containsExactly("qwen4-35b-a3b", "qwen3-7-flash", "glm-4-7-flash");
  }

  @Test
  void theFirstModelAnswersWhenItCan() throws Exception {
    LlmReply reply = appChain().complete(MESSAGES, Mode.SQL);

    assertThat(reply.content()).isEqualTo("qwen4-35b-a3b");
    assertThat(called).containsExactly("qwen4-35b-a3b");
  }

  @Test
  void anUnavailableModelPassesTheCallToTheNextOne() throws Exception {
    failures.put("qwen4-35b-a3b", Kind.LLM_UNAVAILABLE);
    failures.put("qwen3-7-flash", Kind.LLM_UNAVAILABLE);

    LlmReply reply = appChain().complete(MESSAGES, Mode.ANSWER);

    assertThat(reply.content()).isEqualTo("glm-4-7-flash");
    assertThat(called).containsExactly("qwen4-35b-a3b", "qwen3-7-flash", "glm-4-7-flash");
  }

  @Test
  void whenEveryModelIsUnavailableTheLastFailureIsTheAnswer() throws Exception {
    failures.put("qwen4-35b-a3b", Kind.LLM_UNAVAILABLE);
    failures.put("qwen3-7-flash", Kind.LLM_UNAVAILABLE);
    failures.put("glm-4-7-flash", Kind.LLM_UNAVAILABLE);
    FallbackLlmClient chain = appChain();

    assertThatThrownBy(() -> chain.complete(MESSAGES, Mode.SQL))
        .isInstanceOfSatisfying(
            AnalystException.class, e -> assertThat(e.kind()).isEqualTo(Kind.LLM_UNAVAILABLE));
    assertThat(called).hasSize(3);
  }

  @Test
  void whatTheFailedModelsMayHaveCostIsChargedToTheReplyOrTheFailure() throws Exception {
    failures.put("qwen4-35b-a3b", Kind.LLM_UNAVAILABLE);
    failures.put("qwen3-7-flash", Kind.LLM_UNAVAILABLE);

    LlmReply reply = appChain().complete(MESSAGES, Mode.SQL);

    assertThat(reply.model()).isEqualTo("glm-4-7-flash");
    assertThat(reply.costUsd()).isEqualByComparingTo("1.50");

    failures.put("glm-4-7-flash", Kind.LLM_UNAVAILABLE);
    FallbackLlmClient chain = appChain();
    assertThatThrownBy(() -> chain.complete(MESSAGES, Mode.SQL))
        .isInstanceOfSatisfying(
            AnalystException.class, e -> assertThat(e.costUsd()).isEqualByComparingTo("0.75"));
  }

  @Test
  void aWrongKeyOrNoCreditStopsAtOnce() throws Exception {
    FallbackLlmClient chain = appChain();
    for (Kind kind : List.of(Kind.LLM_MISCONFIGURED, Kind.LLM_OUT_OF_CREDIT)) {
      called.clear();
      failures.put("qwen4-35b-a3b", kind);

      assertThatThrownBy(() -> chain.complete(MESSAGES, Mode.SQL))
          .isInstanceOfSatisfying(
              AnalystException.class, e -> assertThat(e.kind()).isEqualTo(kind));
      assertThat(called).containsExactly("qwen4-35b-a3b");
    }
  }

  @Test
  void anEmptyChainIsRefused() {
    assertThatThrownBy(() -> new FallbackLlmClient(List.of()))
        .isInstanceOf(IllegalArgumentException.class);
  }
}
