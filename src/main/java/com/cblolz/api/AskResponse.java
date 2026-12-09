package com.cblolz.api;

import com.cblolz.analyst.Answer;
import com.cblolz.query.QueryResult;
import java.util.List;

/**
 * Body of a successful {@code POST /api/ask}. {@code sql} and {@code data} are null when the data
 * cannot answer the question ({@code answer} then says what is missing). {@code notes} says, in
 * Portuguese, what a limit cut from the result. Cost and tokens stay in the log.
 */
public record AskResponse(
    String answer, String sql, List<String> assumptions, Data data, List<String> notes) {

  /** The rows of the query, with the column names. */
  public record Data(List<String> columns, List<List<Object>> rows) {}

  static AskResponse of(Answer answer) {
    QueryResult result = answer.data();
    if (result == null) {
      return new AskResponse(answer.answer(), null, answer.assumptions(), null, List.of());
    }
    return new AskResponse(
        answer.answer(),
        answer.sql(),
        answer.assumptions(),
        new Data(result.columns().stream().map(QueryResult.Column::name).toList(), result.rows()),
        result.truncations().stream().sorted().map(QueryResult.Truncation::note).toList());
  }
}
