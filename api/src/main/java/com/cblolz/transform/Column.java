package com.cblolz.transform;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Objects;

/**
 * One column of a table the transformer writes: its name, its DuckDB type, whether it takes NULL,
 * and the Java type its values have ({@code T}). See {@link Tables}.
 */
final class Column<T> {

  private final String name;
  private final String sqlType;
  private final boolean nullable;
  private final Class<?> javaType;

  private Column(String name, String sqlType, boolean nullable, Class<?> javaType) {
    this.name = Objects.requireNonNull(name);
    this.sqlType = Objects.requireNonNull(sqlType);
    this.nullable = nullable;
    this.javaType = Objects.requireNonNull(javaType);
  }

  static Column<Integer> integer(String name) {
    return integer(name, false);
  }

  static Column<Integer> integer(String name, boolean nullable) {
    return new Column<>(name, "INTEGER", nullable, Integer.class);
  }

  static Column<String> varchar(String name) {
    return varchar(name, false);
  }

  static Column<String> varchar(String name, boolean nullable) {
    return new Column<>(name, "VARCHAR", nullable, String.class);
  }

  static Column<Boolean> bool(String name) {
    return bool(name, false);
  }

  static Column<Boolean> bool(String name, boolean nullable) {
    return new Column<>(name, "BOOLEAN", nullable, Boolean.class);
  }

  static Column<Double> decimal(String name) {
    return decimal(name, false);
  }

  static Column<Double> decimal(String name, boolean nullable) {
    return new Column<>(name, "DOUBLE", nullable, Double.class);
  }

  static Column<LocalDate> date(String name) {
    return date(name, false);
  }

  static Column<LocalDate> date(String name, boolean nullable) {
    return new Column<>(name, "DATE", nullable, LocalDate.class);
  }

  static Column<LocalDateTime> timestamp(String name) {
    return timestamp(name, false);
  }

  static Column<LocalDateTime> timestamp(String name, boolean nullable) {
    return new Column<>(name, "TIMESTAMP", nullable, LocalDateTime.class);
  }

  static Column<List<Integer>> integerList(String name) {
    return integerList(name, false);
  }

  static Column<List<Integer>> integerList(String name, boolean nullable) {
    return new Column<>(name, "INTEGER[]", nullable, List.class);
  }

  static Column<List<String>> varcharList(String name) {
    return varcharList(name, false);
  }

  static Column<List<String>> varcharList(String name, boolean nullable) {
    return new Column<>(name, "VARCHAR[]", nullable, List.class);
  }

  String name() {
    return name;
  }

  /** DuckDB's name for the type, as {@code duckdb_columns().data_type} reports it. */
  String sqlType() {
    return sqlType;
  }

  boolean nullable() {
    return nullable;
  }

  /**
   * Checks a value's type at run time too: generics are erased, and a raw or unchecked call could
   * still pass anything. NULL is checked when the row is written (a builder may fill a column
   * later).
   */
  void check(Object value, String table) {
    if (value != null && !javaType.isInstance(value)) {
      throw new IllegalArgumentException(
          "%s.%s is %s, cannot store %s %s"
              .formatted(table, name, sqlType, value.getClass().getSimpleName(), value));
    }
  }

  @Override
  public String toString() {
    return name + " " + sqlType + (nullable ? "" : " NOT NULL");
  }
}
