package com.cblolz.analyst;

import static com.cblolz.analyst.ReplyText.plain;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/** The LLM's reply to a SQL call: exactly one of {@code sql} and {@code cannotAnswer}. */
record SqlPlan(String sql, List<String> assumptions, String cannotAnswer) {

  /** Assumptions shown to the user; the rest is dropped. */
  static final int MAX_ASSUMPTIONS = 3;

  /** An assumption longer than this is not a short note on how the question was read: dropped. */
  static final int MAX_ASSUMPTION_CHARS = 200;

  /** A refusal longer than this becomes {@link #GENERIC_REFUSAL}. */
  static final int MAX_REFUSAL_CHARS = 300;

  static final String GENERIC_REFUSAL = "Os dados do cblolz não respondem a essa pergunta.";

  /**
   * Assumptions go to the user, who does not know the database. The prompt asks for plain
   * Portuguese, but a model that just fixed a SQL error tends to note the fix there ("o DuckDB
   * exige QUALIFY antes de ORDER BY"): such an item is dropped.
   */
  private static final Pattern TECHNICAL =
      Pattern.compile(
          "(?iu)\\b(duckdb|sql|select|qualify|order\\s+by|group\\s+by|having|join|"
              + "cl[aá]usulas?|sintaxe|tabelas?|colunas?|schema|query)\\b"
              + "|`|\\b[a-z0-9]+_[a-z0-9_]+\\b");

  SqlPlan {
    assumptions = List.copyOf(assumptions);
  }

  static boolean isTechnical(String assumption) {
    return TECHNICAL.matcher(assumption).find();
  }

  /** Long refusals are not what the field is for (a poem, an injected text): a fixed sentence. */
  static String refusal(String cannotAnswer) {
    String text = plain(cannotAnswer);
    return text.isEmpty() || text.length() > MAX_REFUSAL_CHARS ? GENERIC_REFUSAL : text;
  }

  /** Null when the reply is not the JSON asked for (a fenced ```json block is accepted). */
  static SqlPlan parse(String content, ObjectMapper json) {
    JsonNode node = ReplyText.jsonObject(content, json);
    if (node == null) {
      return null;
    }
    String sql = text(node.get("sql"));
    String cannotAnswer = text(node.get("cannot_answer"));
    List<String> assumptions = new ArrayList<>();
    if (node.path("assumptions").isArray()) {
      node.path("assumptions")
          .forEach(item -> {
            String text = item.isTextual() ? plain(item.asText()) : "";
            if (!text.isEmpty()
                && text.length() <= MAX_ASSUMPTION_CHARS
                && assumptions.size() < MAX_ASSUMPTIONS
                && !isTechnical(text)) {
              assumptions.add(text);
            }
          });
    }
    if ((sql == null) == (cannotAnswer == null)) {
      return null;
    }
    return new SqlPlan(sql, assumptions, cannotAnswer);
  }

  private static String text(JsonNode node) {
    return node != null && node.isTextual() && !node.asText().isBlank()
        ? node.asText().strip()
        : null;
  }
}
