package com.cblolz.analyst;

import com.cblolz.query.QueryResult;
import java.math.BigDecimal;
import java.util.List;

/**
 * The answer to one question, shaped for the API ({@code answer}, {@code sql}, {@code assumptions},
 * {@code data}). When the data cannot answer it, {@code sql} and {@code data} are null and {@code
 * answer} says what is missing.
 */
public record Answer(
    String answer, String sql, List<String> assumptions, QueryResult data, Usage usage) {

  public Answer {
    assumptions = List.copyOf(assumptions);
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
