package com.cblolz.analyst;

import static com.cblolz.analyst.ReplyText.cut;
import static com.cblolz.analyst.ReplyText.plain;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.ArrayList;
import java.util.List;

/**
 * The LLM's reply to the answer call, held to its format whatever the model wrote: a text of at
 * most {@link #MAX_TEXT_CHARS}, or a sentence of at most {@link #MAX_INTRO_CHARS} and up to {@code
 * maxItems} items (one per row the API sends). Each field is one line (whitespace collapsed).
 * Anything else becomes {@link #FALLBACK_ANSWER}.
 */
record WrittenAnswer(String text, List<Answer.Item> items) {

  /** A text answer: one or two sentences. */
  static final int MAX_TEXT_CHARS = 280;

  /** The sentence that says what a list is. */
  static final int MAX_INTRO_CHARS = 150;

  static final int MAX_LABEL_CHARS = 80;

  static final int MAX_VALUE_CHARS = 40;

  /** When the model's answer is not the JSON asked for: the table speaks for itself. */
  static final String FALLBACK_ANSWER = "Veja o resultado na tabela.";

  WrittenAnswer {
    items = List.copyOf(items);
  }

  static WrittenAnswer parse(String content, ObjectMapper json, int maxItems) {
    JsonNode node = ReplyText.jsonObject(content, json);
    String text = node == null ? null : line(node.get("text"));
    List<Answer.Item> items = new ArrayList<>();
    if (node != null && node.path("items").isArray()) {
      for (JsonNode item : node.path("items")) {
        if (items.size() == maxItems) {
          break;
        }
        String label = line(item.get("label"));
        if (label == null) {
          continue;
        }
        String value = line(item.get("value"));
        items.add(
            new Answer.Item(
                cut(label, MAX_LABEL_CHARS), value == null ? "" : cut(value, MAX_VALUE_CHARS)));
      }
    }
    if (text == null) {
      return new WrittenAnswer(FALLBACK_ANSWER, items);
    }
    return new WrittenAnswer(cut(text, items.isEmpty() ? MAX_TEXT_CHARS : MAX_INTRO_CHARS), items);
  }

  private static String line(JsonNode node) {
    if (node == null || !node.isTextual()) {
      return null;
    }
    String text = plain(node.asText());
    return text.isEmpty() ? null : text;
  }
}
