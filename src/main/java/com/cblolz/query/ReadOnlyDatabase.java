package com.cblolz.query;

import java.nio.file.Files;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.TreeSet;
import org.duckdb.DuckDBConnection;

/**
 * The cblolz.duckdb file, opened once (lazily, so the app starts without it) and locked down: read
 * only, no file or network access, no extension loading, bounded memory and threads, and the
 * configuration locked so a query cannot change any of it. Each query gets its own connection to
 * the same instance.
 */
public final class ReadOnlyDatabase implements AutoCloseable {

  private final QueryProperties properties;
  private DuckDBConnection root;
  private Set<String> tables;

  public ReadOnlyDatabase(QueryProperties properties) {
    this.properties = properties;
  }

  /** A new connection to the shared read-only instance. The caller closes it. */
  Connection connect() throws SQLException {
    return open().duplicate();
  }

  /** Names of the tables and views of the schema, lower case: the only ones a query may read. */
  synchronized Set<String> tables() throws SQLException {
    open();
    return tables;
  }

  /**
   * Tables and views of the schema with their columns, types and COMMENTs, in the catalog's order
   * (tables others refer to come first: champions, items, players, teams, games, then the rest).
   */
  DatabaseSchema schema() throws SQLException {
    Map<String, String> comments = new LinkedHashMap<>();
    Map<String, List<DatabaseSchema.Column>> columns = new LinkedHashMap<>();
    try (Connection connection = connect();
        Statement statement = connection.createStatement()) {
      try (ResultSet rs =
          statement.executeQuery(
              "SELECT table_name, comment, table_oid FROM duckdb_tables()"
                  + " WHERE schema_name = 'main' AND NOT internal"
                  + " UNION ALL SELECT view_name, comment, view_oid FROM duckdb_views()"
                  + " WHERE schema_name = 'main' AND NOT internal ORDER BY 3")) {
        while (rs.next()) {
          comments.put(rs.getString(1), rs.getString(2));
          columns.put(rs.getString(1), new ArrayList<>());
        }
      }
      try (ResultSet rs =
          statement.executeQuery(
              "SELECT table_name, column_name, data_type, comment FROM duckdb_columns()"
                  + " WHERE schema_name = 'main' AND NOT internal ORDER BY table_oid, column_index")) {
        while (rs.next()) {
          List<DatabaseSchema.Column> list = columns.get(rs.getString(1));
          if (list != null) {
            list.add(new DatabaseSchema.Column(rs.getString(2), rs.getString(3), rs.getString(4)));
          }
        }
      }
    }
    List<DatabaseSchema.Table> tables = new ArrayList<>();
    comments.forEach(
        (name, comment) -> tables.add(new DatabaseSchema.Table(name, comment, columns.get(name))));
    return new DatabaseSchema(tables);
  }

  private synchronized DuckDBConnection open() throws SQLException {
    if (root == null) {
      if (!Files.isRegularFile(properties.database())) {
        throw new SQLException("Database file not found: " + properties.database());
      }
      Properties config = new Properties();
      config.setProperty("duckdb.read_only", "true");
      config.setProperty("enable_external_access", "false");
      config.setProperty("autoinstall_known_extensions", "false");
      config.setProperty("autoload_known_extensions", "false");
      config.setProperty("memory_limit", properties.memoryLimit());
      config.setProperty("threads", String.valueOf(properties.threads()));
      // Nothing spills to disk: a query past memory_limit fails instead of filling the disk (the
      // default allows 90% of the free space, in <database>.tmp).
      config.setProperty("temp_directory", "");
      config.setProperty("jdbc_stream_results", "true");
      config.setProperty("lock_configuration", "true");
      DuckDBConnection connection =
          (DuckDBConnection)
              DriverManager.getConnection(
                  "jdbc:duckdb:" + properties.database().toAbsolutePath(), config);
      Set<String> names = new TreeSet<>();
      try (Statement statement = connection.createStatement();
          ResultSet rs =
              statement.executeQuery(
                  "SELECT table_name FROM duckdb_tables() WHERE schema_name = 'main' AND NOT internal"
                      + " UNION SELECT view_name FROM duckdb_views()"
                      + " WHERE schema_name = 'main' AND NOT internal")) {
        while (rs.next()) {
          names.add(rs.getString(1).toLowerCase(Locale.ROOT));
        }
      } catch (SQLException e) {
        connection.close();
        throw e;
      }
      tables = Set.copyOf(names);
      root = connection;
    }
    return root;
  }

  @Override
  public synchronized void close() throws SQLException {
    if (root != null) {
      root.close();
      root = null;
    }
  }
}
