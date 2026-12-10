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

  /** A limit that cut the result, with a Portuguese note for the answer. */
  public enum Truncation {
    ROWS("Mostrando só as primeiras linhas do resultado."),
    CELL_TEXT("Algum texto longo foi cortado."),
    LIST("Alguma lista longa foi cortada."),
    RESPONSE_SIZE("O resultado era grande demais e foi cortado.");

    private final String note;

    Truncation(String note) {
      this.note = note;
    }

    public String note() {
      return note;
    }
  }

  public boolean truncated() {
    return !truncations.isEmpty();
  }
}
