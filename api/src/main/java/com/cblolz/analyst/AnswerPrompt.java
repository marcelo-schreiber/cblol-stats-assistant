package com.cblolz.analyst;

import com.cblolz.analyst.LlmClient.Message;
import com.cblolz.query.QueryResult;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * The call that writes the answer: the question, the assumptions, the SQL and the rows the API will
 * send, with notes on what was cut.
 */
final class AnswerPrompt {

  /** Bytes of rows shown to the LLM; the rows are halved until they fit. */
  static final int MAX_ROWS_BYTES = 8 * 1024;

  private AnswerPrompt() {}

  /**
   * @param maxRows rows the API sends at most ({@code query.max-rows}): the model sees as many
   */
  static List<Message> messages(
      String question, SqlPlan plan, QueryResult result, int maxRows, ObjectMapper json) {
    ArrayNode columns = json.createArrayNode();
    result.columns().forEach(column -> columns.add(column.name()));
    List<String> notes = new ArrayList<>();
    result.truncations().forEach(t -> notes.add(QueryFeedback.note(t)));
    int shown = Math.min(result.rows().size(), maxRows);
    String rows;
    while (true) {
      rows = json.valueToTree(result.rows().subList(0, shown)).toString();
      if (rows.getBytes(StandardCharsets.UTF_8).length <= MAX_ROWS_BYTES || shown <= 1) {
        break;
      }
      shown = shown / 2;
    }
    if (shown < result.rows().size()) {
      notes.add(
          "Aqui aparecem só as primeiras %d de %d linhas do resultado."
              .formatted(shown, result.rows().size()));
    }
    StringBuilder text = new StringBuilder(SqlPrompt.question(question)).append('\n');
    if (!plan.assumptions().isEmpty()) {
      text.append("Suposições: ").append(String.join("; ", plan.assumptions())).append('\n');
    }
    text.append("SQL executado: ").append(plan.sql()).append('\n');
    text.append("Colunas: ").append(columns).append('\n');
    text.append("Linhas: ").append(rows).append('\n');
    if (!notes.isEmpty()) {
      text.append("Notas: ").append(String.join(" ", notes)).append('\n');
    }
    return List.of(Message.system(SqlPrompt.answerSystem()), Message.user(text.toString()));
  }
}
