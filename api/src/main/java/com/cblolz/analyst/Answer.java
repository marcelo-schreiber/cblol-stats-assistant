package com.cblolz.analyst;

import com.cblolz.query.QueryResult;
import java.math.BigDecimal;
import java.util.List;

/**
 * The answer to one question. It is either a short text ({@code items} empty) or a list: {@code
 * answer} says what the list is and {@code items} holds up to 50 label/value pairs. When the data
 * cannot answer it, {@code sql} and {@code data} are null and {@code answer} says what is missing.
 */
public record Answer(
    String answer,
    List<Item> items,
    String sql,
    List<String> assumptions,
    QueryResult data,
    Usage usage) {

  public Answer {
    items = List.copyOf(items);
    assumptions = List.copyOf(assumptions);
  }

  /** A text answer (or none). */
  public Answer(
      String answer, String sql, List<String> assumptions, QueryResult data, Usage usage) {
    this(answer, List.of(), sql, assumptions, data, usage);
  }

  /** One line of a list answer: a name and its number, already formatted ("46,7%"). */
  public record Item(String label, String value) {}

  /** The text and the items as lines ("1. LOUD: 12 vitórias"), or null without an answer. */
  public String fullText() {
    if (answer == null) {
      return null;
    }
    StringBuilder text = new StringBuilder(answer);
    for (int i = 0; i < items.size(); i++) {
      Item item = items.get(i);
      text.append('\n').append(i + 1).append(". ").append(item.label());
      if (!item.value().isEmpty()) {
        text.append(": ").append(item.value());
      }
    }
    return text.toString();
  }

  /**
   * What answering cost: calls, tokens, estimated US$ and time. {@code heavyQueries} counts SQL
   * attempts that ran out of memory or time (each may have cost a new worker process).
   */
  public record Usage(
      String model,
      boolean thinking,
      int llmCalls,
      int sqlAttempts,
      int heavyQueries,
      int promptTokens,
      int cachedTokens,
      int completionTokens,
      int reasoningTokens,
      BigDecimal costUsd,
      long millis) {}
}
