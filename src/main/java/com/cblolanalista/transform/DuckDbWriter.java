package com.cblolanalista.transform;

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
 * Writes rows into a new DuckDB file. Rows are maps from column name to value; the column list and
 * types come from the schema itself, so a misspelled or missing column fails loudly. Rows go in
 * through the DuckDB appender: a JDBC batch runs one INSERT per row, which is too slow for the
 * ~130k timeline rows.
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

  void insert(String table, Collection<Map<String, Object>> rows) {
    if (rows.isEmpty()) {
      return;
    }
    Map<String, String> columns = columnTypes(table);
    try (DuckDBAppender appender =
        connection.unwrap(DuckDBConnection.class).createAppender("main", table)) {
      for (Map<String, Object> row : rows) {
        if (!row.keySet().equals(columns.keySet())) {
          throw new IllegalArgumentException(
              "Row for %s has columns %s, schema has %s"
                  .formatted(table, row.keySet(), columns.keySet()));
        }
        appender.beginRow();
        for (Map.Entry<String, String> column : columns.entrySet()) {
          append(appender, row.get(column.getKey()), column.getValue(), table, column.getKey());
        }
        appender.endRow();
      }
      appender.flush();
    } catch (SQLException e) {
      throw new IllegalStateException("Insert into " + table + " failed: " + e.getMessage(), e);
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

  /** The appender does not convert types: each value must match its column's type. */
  private static void append(
      DuckDBAppender appender, Object value, String type, String table, String column)
      throws SQLException {
    switch (value) {
      case null -> appender.appendNull();
      case Integer number when "INTEGER".equals(type) -> appender.append(number.intValue());
      case Double number when "DOUBLE".equals(type) -> appender.append(number.doubleValue());
      case Boolean flag when "BOOLEAN".equals(type) -> appender.append(flag.booleanValue());
      case String text when "VARCHAR".equals(type) -> appender.append(text);
      // Leaguepedia times look like "2025-01-25 17:00:00".
      case String text when "TIMESTAMP".equals(type) ->
          appender.append(LocalDateTime.parse(text.strip().replace(' ', 'T')));
      case LocalDate date when "DATE".equals(type) -> appender.append(date);
      case List<?> list when type.endsWith("[]") -> appender.append(list);
      default ->
          throw new IllegalArgumentException(
              "%s.%s is %s, cannot store %s %s"
                  .formatted(table, column, type, value.getClass().getSimpleName(), value));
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
