package com.cblolz.analyst;

import java.math.BigDecimal;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.function.Function;

/** An LlmClient that answers from a script and records every call. */
final class ScriptedLlm implements LlmClient {

  record Call(List<Message> messages, Mode mode) {

    String lastUserText() {
      return messages.getLast().text();
    }
  }

  static final BigDecimal COST = new BigDecimal("0.0002");

  private final Deque<Function<Call, LlmReply>> script = new ArrayDeque<>();
  private final List<Call> calls = new ArrayList<>();

  static LlmReply reply(String content) {
    return new LlmReply(content, 9000, 8000, 100, 0, COST, 5, "qwen3-7-flash");
  }

  /**
   * A reply with this content. For the answer call, plain text stands for {@code {"text": ...,
   * "items": null}} (the format the model is asked for); JSON goes as it is.
   */
  ScriptedLlm then(String content) {
    script.add(call ->
        reply(
            call.mode() == Mode.ANSWER && !content.strip().startsWith("{")
                ? "{\"text\": %s, \"items\": null}"
                    .formatted(FakeLlmServer.JSON.valueToTree(content))
                : content));
    return this;
  }

  ScriptedLlm then(Function<Call, LlmReply> step) {
    script.add(step);
    return this;
  }

  ScriptedLlm thenSql(String sql) {
    return then(
        "{\"sql\": %s, \"assumptions\": [\"Considerei todos os jogos.\"], \"cannot_answer\": null}"
            .formatted(FakeLlmServer.JSON.valueToTree(sql)));
  }

  List<Call> calls() {
    return calls;
  }

  List<Mode> modes() {
    return calls.stream().map(Call::mode).toList();
  }

  @Override
  public synchronized LlmReply complete(List<Message> messages, Mode mode) {
    Call call = new Call(List.copyOf(messages), mode);
    calls.add(call);
    if (script.isEmpty()) {
      throw new AssertionError("Unexpected LLM call #" + calls.size() + " (" + mode + ")");
    }
    return script.poll().apply(call);
  }
}
