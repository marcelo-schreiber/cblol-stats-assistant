package com.cblolz.query;

import java.util.List;
import java.util.Set;

/**
 * Rows of a query, with values already JSON-friendly: numbers, text, booleans, ISO date-times,
 * lists and nulls. When a limit cut something, {@code truncations} says what.
 */
public record QueryResult(
    List<Column> columns, List<List<Object>> rows, Set<Truncation> truncations) {

  public QueryResult {
    columns = List.copyOf(columns);
    rows = List.copyOf(rows);
    truncations = Set.copyOf(truncations);
  }

  public record Column(String name, String type) {}

  /** A limit that cut the result (the analyst words the note the user and the LLM read). */
  public enum Truncation {
    ROWS,
    CELL_TEXT,
    LIST,
    RESPONSE_SIZE
  }

  public boolean truncated() {
    return !truncations.isEmpty();
  }
}
