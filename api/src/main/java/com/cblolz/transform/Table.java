package com.cblolz.transform;

import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

/** A table the transformer writes: its name and its columns in the schema's order. */
final class Table {

  private final String name;
  private final List<Column<?>> columns;
  private final Map<Column<?>, Integer> index = new IdentityHashMap<>();

  Table(String name, Column<?>... columns) {
    this.name = name;
    this.columns = List.of(columns);
    for (int i = 0; i < columns.length; i++) {
      if (index.put(columns[i], i) != null) {
        throw new IllegalArgumentException(name + " lists " + columns[i].name() + " twice");
      }
    }
  }

  String name() {
    return name;
  }

  List<Column<?>> columns() {
    return columns;
  }

  /** A new, empty row of this table. */
  Row row() {
    return new Row(this);
  }

  int indexOf(Column<?> column) {
    Integer i = index.get(column);
    if (i == null) {
      throw new IllegalArgumentException(column.name() + " is not a column of " + name);
    }
    return i;
  }

  @Override
  public String toString() {
    return name + columns;
  }
}
