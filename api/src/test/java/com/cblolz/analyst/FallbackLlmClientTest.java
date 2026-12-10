package com.cblolz.analyst;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.cblolz.analyst.AnalystException.Kind;
import com.cblolz.analyst.LlmClient.Message;
import com.cblolz.analyst.LlmClient.Mode;
import com.cblolz.analyst.LlmProperties.Thinking;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** The app's model chain: the next model only when the provider fails for this one. */
class FallbackLlmClientTest {

  private static final List<Message> MESSAGES = List.of(Message.user("Quantos jogos?"));

  private final List<String> called = new ArrayList<>();
  private final Map<String, Kind> failures = new HashMap<>();

  /** A client per model that fails with the configured kind, or answers with its model's name. */
  private LlmClient client(LlmProperties settings) {
    String model = settings.model();
    return (messages, mode) -> {
      called.add(model);
      Kind kind = failures.get(model);
      if (kind != null) {
        throw new AnalystException(kind, "HTTP 503 from the LLM");
      }
      return new LlmReply(model, 10, 0, 5, 0, BigDecimal.ONE, 1);
    };
  }

  private FallbackLlmClient chain(String... fallbacks) {
    return FallbackLlmClient.of(
        LlmTestSupport.properties("http://llm", "qwen3-6-35b-a3b", Thinking.OFF),
        List.of(fallbacks),
        this::client);
  }

  @Test
  void theConfiguredModelAnswersWhenItCan() {
    LlmReply reply = chain("qwen3-7-flash", "glm-4-7-flash").complete(MESSAGES, Mode.SQL);

    assertThat(reply.content()).isEqualTo("qwen3-6-35b-a3b");
    assertThat(called).containsExactly("qwen3-6-35b-a3b");
  }

  @Test
  void anUnavailableModelPassesTheCallToTheNextOne() {
    failures.put("qwen3-6-35b-a3b", Kind.LLM_UNAVAILABLE);
    failures.put("qwen3-7-flash", Kind.LLM_UNAVAILABLE);

    LlmReply reply = chain("qwen3-7-flash", "glm-4-7-flash").complete(MESSAGES, Mode.ANSWER);

    assertThat(reply.content()).isEqualTo("glm-4-7-flash");
    assertThat(called).containsExactly("qwen3-6-35b-a3b", "qwen3-7-flash", "glm-4-7-flash");
  }

  @Test
  void whenEveryModelIsUnavailableTheLastFailureIsTheAnswer() {
    failures.put("qwen3-6-35b-a3b", Kind.LLM_UNAVAILABLE);
    failures.put("qwen3-7-flash", Kind.LLM_UNAVAILABLE);

    assertThatThrownBy(() -> chain("qwen3-7-flash").complete(MESSAGES, Mode.SQL))
        .isInstanceOfSatisfying(
            AnalystException.class, e -> assertThat(e.kind()).isEqualTo(Kind.LLM_UNAVAILABLE));
    assertThat(called).containsExactly("qwen3-6-35b-a3b", "qwen3-7-flash");
  }

  @Test
  void aWrongKeyOrNoCreditStopsAtOnce() {
    for (Kind kind : List.of(Kind.LLM_MISCONFIGURED, Kind.LLM_OUT_OF_CREDIT)) {
      called.clear();
      failures.put("qwen3-6-35b-a3b", kind);

      assertThatThrownBy(() -> chain("qwen3-7-flash").complete(MESSAGES, Mode.SQL))
          .isInstanceOfSatisfying(
              AnalystException.class, e -> assertThat(e.kind()).isEqualTo(kind));
      assertThat(called).containsExactly("qwen3-6-35b-a3b");
    }
  }

  @Test
  void eachModelOnceInOrderAndUnknownModelsRefused() {
    assertThat(chain(" qwen3-7-flash ", "", "qwen3-6-35b-a3b", "qwen3-7-flash").modelNames())
        .containsExactly("qwen3-6-35b-a3b", "qwen3-7-flash");
    assertThat(chain().modelNames()).containsExactly("qwen3-6-35b-a3b");
    assertThatThrownBy(() -> chain("gpt-9"))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("llm.fallback-models: gpt-9");
  }
}
