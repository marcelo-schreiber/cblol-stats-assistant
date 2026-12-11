package com.cblolz.api;

import com.cblolz.analyst.Answer;
import com.cblolz.analyst.QueryFeedback;
import com.cblolz.query.QueryResult;
import java.util.List;

/**
 * Body of a successful {@code POST /api/ask}: a short text, or a sentence ({@code answer}) and a
 * list of {@code items}; the assumptions; and the rows. {@code data} is null when the data cannot
 * answer the question ({@code answer} then says what is missing). {@code notes} says, in
 * Portuguese, what a limit cut from the result. The SQL, cost and tokens stay on the server.
 */
public record AskResponse(
    String answer,
    List<Answer.Item> items,
    List<String> assumptions,
    Data data,
    List<String> notes) {

  /** The rows of the query, with the column names. */
  public record Data(List<String> columns, List<List<Object>> rows) {}

  static AskResponse of(Answer answer) {
    QueryResult result = answer.data();
    if (result == null) {
      return new AskResponse(
          answer.answer(), answer.items(), answer.assumptions(), null, List.of());
    }
    return new AskResponse(
        answer.answer(),
        answer.items(),
        answer.assumptions(),
        new Data(result.columns().stream().map(QueryResult.Column::name).toList(), result.rows()),
        result.truncations().stream().sorted().map(QueryFeedback::note).toList());
  }
}
