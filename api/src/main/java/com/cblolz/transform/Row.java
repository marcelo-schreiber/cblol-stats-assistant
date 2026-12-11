package com.cblolz.transform;

import java.util.ArrayList;
import java.util.List;

/**
 * One row of a {@link Table}, filled column by column. Every column must be set (NULL included, for
 * a nullable column) before it is written.
 */
final class Row {

  private final Table table;
  private final Object[] values;
  private final boolean[] set;

  Row(Table table) {
    this.table = table;
    this.values = new Object[table.columns().size()];
    this.set = new boolean[values.length];
  }

  Table table() {
    return table;
  }

  /** Sets (or replaces) a column of this row's table; a column of another table fails. */
  <T> Row set(Column<T> column, T value) {
    int i = table.indexOf(column);
    column.check(value, table.name());
    values[i] = value;
    set[i] = true;
    return this;
  }

  @SuppressWarnings("unchecked")
  <T> T get(Column<T> column) {
    return (T) values[table.indexOf(column)];
  }

  /** The values in column order. */
  Object[] values() {
    List<String> missing = new ArrayList<>();
    for (int i = 0; i < set.length; i++) {
      if (!set[i]) {
        missing.add(table.columns().get(i).name());
      }
    }
    if (!missing.isEmpty()) {
      throw new IllegalStateException("Row for " + table.name() + " misses " + missing);
    }
    for (int i = 0; i < values.length; i++) {
      Column<?> column = table.columns().get(i);
      if (values[i] == null && !column.nullable()) {
        throw new IllegalStateException("%s.%s is NOT NULL".formatted(table.name(), column.name()));
      }
    }
    return values.clone();
  }
}
