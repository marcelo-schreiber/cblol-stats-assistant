package com.cblolz.query;

import java.util.List;

/**
 * The tables the generated SQL may read, as the database describes them: names, types and the
 * Portuguese COMMENTs written for the LLM. Read from the database itself (the source of truth), in
 * creation order, for the prompt of the question → SQL step.
 */
public record DatabaseSchema(List<Table> tables) {

  public DatabaseSchema {
    tables = List.copyOf(tables);
  }

  public record Table(String name, String comment, List<Column> columns) {

    public Table {
      columns = List.copyOf(columns);
    }
  }

  public record Column(String name, String type, String comment) {}
}
