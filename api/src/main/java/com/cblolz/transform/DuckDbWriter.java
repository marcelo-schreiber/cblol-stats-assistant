package com.cblolz.transform;

import static java.nio.charset.StandardCharsets.UTF_8;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.duckdb.DuckDBAppender;
import org.duckdb.DuckDBConnection;

/**
 * Writes rows into a new DuckDB file. Rows are typed ({@link Tables}): each table's definition is
 * checked against the schema itself before writing, so a misspelled, missing or retyped column
 * fails loudly. Rows go in through the DuckDB appender: a JDBC batch runs one INSERT per row, which
 * is too slow for the ~130k timeline rows.
 */
final class DuckDbWriter implements AutoCloseable {

  private final Connection connection;

  DuckDbWriter(String jdbcPath) throws SQLException {
    this.connection = DriverManager.getConnection("jdbc:duckdb:" + jdbcPath);
  }

  /** Runs a script whose statements each end with ";" at the end of a line. */
  void runScript(String resource) {
    String script;
    try (InputStream in = DuckDbWriter.class.getResourceAsStream(resource)) {
      if (in == null) {
        throw new IllegalStateException("Missing resource " + resource);
      }
      script = new String(in.readAllBytes(), UTF_8);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
    StringBuilder statement = new StringBuilder();
    for (String line : script.split("\n")) {
      if (line.strip().startsWith("--")) {
        continue;
      }
      statement.append(line).append('\n');
      if (line.stripTrailing().endsWith(";")) {
        execute(statement.toString());
        statement.setLength(0);
      }
    }
    if (!statement.toString().isBlank()) {
      throw new IllegalStateException("Script " + resource + " ends without ';'");
    }
  }

  /**
   * Writes {@code rows} into {@code table}, after checking the table's definition against the
   * schema: the same columns, in the same order, with the same types.
   */
  void insert(Table table, Collection<Row> rows) {
    check(table);
    if (rows.isEmpty()) {
      return;
    }
    List<Column<?>> columns = table.columns();
    try (DuckDBAppender appender =
        connection.unwrap(DuckDBConnection.class).createAppender("main", table.name())) {
      for (Row row : rows) {
        if (row.table() != table) {
          throw new IllegalArgumentException(
              "A row of %s given for %s".formatted(row.table().name(), table.name()));
        }
        Object[] values = row.values();
        appender.beginRow();
        for (int i = 0; i < values.length; i++) {
          append(appender, values[i], columns.get(i));
        }
        appender.endRow();
      }
      appender.flush();
    } catch (SQLException e) {
      throw new IllegalStateException(
          "Insert into " + table.name() + " failed: " + e.getMessage(), e);
    }
  }

  /** The table's columns must be the schema's: names, order and types. */
  void check(Table table) {
    Map<String, String> schema = columnTypes(table.name());
    Map<String, String> defined = new LinkedHashMap<>();
    table.columns().forEach(column -> defined.put(column.name(), column.sqlType()));
    if (!List.copyOf(schema.entrySet()).equals(List.copyOf(defined.entrySet()))) {
      throw new IllegalStateException(
          "Tables.%s does not match db/schema.sql: schema has %s, Tables has %s"
              .formatted(table.name(), schema, defined));
    }
  }

  /** Every table and view with its row count. */
  Map<String, Long> rowCounts() {
    Map<String, Long> counts = new LinkedHashMap<>();
    for (String table :
        queryStrings("SELECT table_name FROM duckdb_tables() WHERE NOT internal ORDER BY 1")) {
      counts.put(
          table,
          queryStrings("SELECT count(*) FROM " + table).stream().mapToLong(Long::parseLong).sum());
    }
    return counts;
  }

  void checkpoint() {
    execute("CHECKPOINT");
  }

  @Override
  public void close() throws SQLException {
    connection.close();
  }

  /** The appender does not convert types: each value is appended as its column's type. */
  private static void append(DuckDBAppender appender, Object value, Column<?> column)
      throws SQLException {
    if (value == null) {
      appender.appendNull();
      return;
    }
    switch (column.sqlType()) {
      case "INTEGER" -> appender.append(((Integer) value).intValue());
      case "DOUBLE" -> appender.append(((Double) value).doubleValue());
      case "BOOLEAN" -> appender.append(((Boolean) value).booleanValue());
      case "VARCHAR" -> appender.append((String) value);
      case "TIMESTAMP" -> appender.append((LocalDateTime) value);
      case "DATE" -> appender.append((LocalDate) value);
      case "INTEGER[]", "VARCHAR[]" -> appender.append((List<?>) value);
      default -> throw new IllegalArgumentException("No appender for " + column);
    }
  }

  private Map<String, String> columnTypes(String table) {
    Map<String, String> columns = new LinkedHashMap<>();
    try (PreparedStatement query =
        connection.prepareStatement(
            "SELECT column_name, data_type FROM duckdb_columns()"
                + " WHERE table_name = ? ORDER BY column_index")) {
      query.setString(1, table);
      try (ResultSet rs = query.executeQuery()) {
        while (rs.next()) {
          columns.put(rs.getString(1), rs.getString(2));
        }
      }
    } catch (SQLException e) {
      throw new IllegalStateException(e);
    }
    if (columns.isEmpty()) {
      throw new IllegalArgumentException("Unknown table " + table);
    }
    return columns;
  }

  private List<String> queryStrings(String sql) {
    List<String> values = new ArrayList<>();
    try (Statement statement = connection.createStatement();
        ResultSet rs = statement.executeQuery(sql)) {
      while (rs.next()) {
        values.add(rs.getString(1));
      }
    } catch (SQLException e) {
      throw new IllegalStateException(e);
    }
    return values;
  }

  private void execute(String sql) {
    try (Statement statement = connection.createStatement()) {
      statement.execute(sql);
    } catch (SQLException e) {
      throw new IllegalStateException("SQL failed: " + e.getMessage() + "\n" + sql, e);
    }
  }
}
