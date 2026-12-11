package com.cblolz.eval;

import com.cblolz.TestDatabase;
import com.cblolz.analyst.AnalystException;
import com.cblolz.analyst.LlmClient;
import com.cblolz.analyst.LlmProperties;
import com.cblolz.analyst.LlmProperties.ModelProfile;
import com.cblolz.analyst.LlmProperties.StructuredOutput;
import com.cblolz.analyst.LlmProperties.Thinking;
import com.cblolz.analyst.LlmProperties.ThinkingLimit;
import com.cblolz.analyst.LlmReply;
import com.cblolz.query.QueryProperties;
import com.cblolz.query.QueryResult;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.math.BigDecimal;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.util.unit.DataSize;

/** Settings, results and a fake LLM for the eval tests. */
final class EvalTestSupport {

  private EvalTestSupport() {}

  static QueryProperties limits() {
    return new QueryProperties(
        TestDatabase.fixture(),
        200,
        2000,
        100,
        262_144,
        Duration.ofSeconds(5),
        "128MB",
        1,
        10_000,
        64,
        2,
        Duration.ofSeconds(2),
        new QueryProperties.Worker(
            DataSize.ofMegabytes(256),
            DataSize.ofMegabytes(64),
            Duration.ofSeconds(30),
            Duration.ofSeconds(2),
            false));
  }

  static LlmProperties llm(String model) {
    return llm(model, List.of());
  }

  /** With llm.model-priority set (model may be empty: the first of the priority). */
  static LlmProperties llm(String model, List<String> priority) {
    ModelProfile cheap =
        new ModelProfile(
            StructuredOutput.JSON_SCHEMA,
            ThinkingLimit.BUDGET,
            new BigDecimal("0.03"),
            new BigDecimal("0.13"),
            new BigDecimal("0.006"));
    return new LlmProperties(
        "http://unused",
        "sk-test-key",
        model,
        priority,
        Thinking.ON,
        "low",
        1024,
        1024,
        2048,
        0.2,
        7,
        Duration.ofSeconds(5),
        Duration.ofSeconds(60),
        Duration.ZERO,
        3,
        4,
        500,
        new BigDecimal("0.11"),
        0,
        Duration.ofMillis(10),
        Map.of("model-a", cheap, "model-b", cheap));
  }

  /** A result with the given column names; each row is a list of values. */
  static QueryResult result(List<String> columns, List<List<Object>> rows) {
    return result(columns, rows, Set.of());
  }

  static QueryResult result(
      List<String> columns, List<List<Object>> rows, Set<QueryResult.Truncation> truncations) {
    List<QueryResult.Column> described = new ArrayList<>();
    columns.forEach(name -> described.add(new QueryResult.Column(name, "VARCHAR")));
    return new QueryResult(described, rows, truncations);
  }

  /**
   * Answers SQL calls from a plan per question, and answer calls with the rows it was shown (so the
   * text cites the result). Every call costs {@link #COST}.
   */
  static final class FakeLlm implements LlmClient {

    static final BigDecimal COST = new BigDecimal("0.001");

    private static final ObjectMapper JSON = new ObjectMapper();

    private final Map<String, Object> plans = new HashMap<>();
    final List<String> questions = new ArrayList<>();

    FakeLlm sql(String question, String sql) {
      ObjectNode plan = JSON.createObjectNode().put("sql", sql).putNull("cannot_answer");
      plan.putArray("assumptions").add("Considerei todos os jogos.");
      plans.put(question, plan.toString());
      return this;
    }

    FakeLlm refuse(String question) {
      ObjectNode plan = JSON.createObjectNode().putNull("sql").put("cannot_answer", "Não tenho.");
      plan.putArray("assumptions");
      plans.put(question, plan.toString());
      return this;
    }

    FakeLlm fail(String question, AnalystException failure) {
      plans.put(question, failure);
      return this;
    }

    @Override
    public LlmReply complete(List<Message> messages, Mode mode) {
      String text = messages.get(1).text();
      if (mode == Mode.ANSWER) {
        String rows =
            text.lines().filter(line -> line.startsWith("Linhas: ")).findFirst().orElse("");
        return reply(
            "{\"text\": %s, \"items\": null}"
                .formatted(
                    new com.fasterxml.jackson.databind.ObjectMapper()
                        .valueToTree("Resultado. " + rows)));
      }
      String question = text.replaceFirst("^Pergunta: ", "");
      questions.add(question);
      Object plan = plans.get(question);
      if (plan instanceof AnalystException failure) {
        throw failure;
      }
      if (plan == null) {
        throw new AssertionError("No plan for " + question);
      }
      return reply((String) plan);
    }

    private static LlmReply reply(String content) {
      return new LlmReply(content, 100, 50, 10, 0, COST, 1, "fake");
    }
  }
}
