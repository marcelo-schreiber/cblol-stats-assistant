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
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The cblolz.duckdb file, opened once (lazily, so the app starts without it) and locked down: read
 * only, no file or network access, no extension loading, bounded memory, threads and expression
 * depth, and the configuration locked so a query cannot change any of it. Opening checks that
 * DuckDB really applied each of these settings and fails otherwise. Each query gets its own
 * connection to the same instance (a DuckDB connection is not safe for concurrent statements);
 * nothing but that check and the table list runs on the root connection.
 *
 * <p>Every access to the root connection and the table list holds this object's lock.
 */
public final class ReadOnlyDatabase implements AutoCloseable {

  private static final Logger log = LoggerFactory.getLogger(ReadOnlyDatabase.class);

  /**
   * DuckDB's max_expression_depth (default 1000). Its parser, binder and planner recurse on the
   * native stack, and a stack overflow there takes the whole process down, not just the query. Real
   * questions nest far less (the validator already caps the parse tree at query.max-depth JSON
   * levels, about 2 per expression level), and this stops a deeper query in the parser, before it
   * gets to the validator.
   */
  static final int MAX_EXPRESSION_DEPTH = 100;

  private final QueryProperties properties;
  private DuckDBConnection root;
  private Set<String> tables;

  public ReadOnlyDatabase(QueryProperties properties) {
    this.properties = properties;
  }

  /**
   * A new connection to the shared read-only instance. The caller closes it. If the root connection
   * is broken (closed under us), it is opened again once.
   */
  synchronized Connection connect() throws SQLException {
    try {
      return open().duplicate();
    } catch (SQLException e) {
      log.warn(
          "Reopening the database: {}",
          WorkerProtocol.oneLine(e.getMessage(), QueryEngine.MAX_LOG_DETAIL_CHARS));
      discard();
      return open().duplicate();
    }
  }

  /**
   * Drops the root connection so the next {@link #connect()} opens the database again: after a
   * fatal DuckDB error the instance is invalidated, and every later query on it fails. Connections
   * already handed out keep the old instance until they are closed.
   */
  synchronized void discard() {
    if (root != null) {
      try {
        root.close();
      } catch (SQLException e) {
        log.debug("Closing the broken root connection failed: {}", e.getMessage());
      }
      root = null;
      tables = null;
    }
  }

  /**
   * Whether the open instance still runs a query ({@code SELECT 1} on a new connection). When it
   * does not (closed, or invalidated by a fatal error), it is discarded and false returned. Opens
   * nothing: false also when nothing is open.
   */
  synchronized boolean alive() {
    if (root != null) {
      try (Connection connection = root.duplicate();
          Statement statement = connection.createStatement();
          ResultSet rs = statement.executeQuery("SELECT 1")) {
        if (rs.next() && rs.getInt(1) == 1) {
          return true;
        }
      } catch (SQLException e) {
        log.warn(
            "The database does not answer: {}",
            WorkerProtocol.oneLine(e.getMessage(), QueryEngine.MAX_LOG_DETAIL_CHARS));
      }
      discard();
    }
    return false;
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
      config.setProperty("max_expression_depth", String.valueOf(MAX_EXPRESSION_DEPTH));
      // Lower memory on big aggregations and sorts. Queries that need an order say ORDER BY.
      config.setProperty("preserve_insertion_order", "false");
      config.setProperty("lock_configuration", "true");
      DuckDBConnection connection =
          (DuckDBConnection)
              DriverManager.getConnection(
                  "jdbc:duckdb:" + properties.database().toAbsolutePath(), config);
      Set<String> names = new TreeSet<>();
      try (Statement statement = connection.createStatement()) {
        checkHardening(statement, properties.threads());
        try (ResultSet rs =
            statement.executeQuery(
                "SELECT table_name FROM duckdb_tables() WHERE schema_name = 'main' AND NOT internal"
                    + " UNION SELECT view_name FROM duckdb_views()"
                    + " WHERE schema_name = 'main' AND NOT internal")) {
          while (rs.next()) {
            names.add(rs.getString(1).toLowerCase(Locale.ROOT));
          }
        }
      } catch (SQLException | RuntimeException e) {
        connection.close();
        throw e;
      }
      tables = Set.copyOf(names);
      root = connection;
    }
    return root;
  }

  /**
   * Fails unless DuckDB applied every setting the security depends on. Some are keys of the JDBC
   * driver ({@code duckdb.read_only}), which a new driver version could rename or ignore without an
   * error. The memory limit is left out: DuckDB reports it rounded in another unit, and the
   * worker's RLIMIT_DATA is the real cap.
   */
  static void checkHardening(Statement statement, int threads) throws SQLException {
    try (ResultSet rs =
        statement.executeQuery(
            "SELECT current_setting('access_mode'), current_setting('enable_external_access'),"
                + " current_setting('lock_configuration'),"
                + " current_setting('autoload_known_extensions'),"
                + " current_setting('autoinstall_known_extensions'),"
                + " current_setting('max_expression_depth'),"
                + " current_setting('preserve_insertion_order'),"
                + " current_setting('temp_directory'), current_setting('threads')")) {
      if (!rs.next()) {
        throw new SQLException("DuckDB hardening not applied: no settings");
      }
      List<String> wrong = new ArrayList<>();
      if (!"read_only".equalsIgnoreCase(rs.getString(1))) {
        wrong.add("access_mode=" + rs.getString(1));
      }
      if (rs.getBoolean(2)) {
        wrong.add("enable_external_access=true");
      }
      if (!rs.getBoolean(3)) {
        wrong.add("lock_configuration=false");
      }
      if (rs.getBoolean(4)) {
        wrong.add("autoload_known_extensions=true");
      }
      if (rs.getBoolean(5)) {
        wrong.add("autoinstall_known_extensions=true");
      }
      if (rs.getLong(6) != MAX_EXPRESSION_DEPTH) {
        wrong.add("max_expression_depth=" + rs.getLong(6));
      }
      if (rs.getBoolean(7)) {
        wrong.add("preserve_insertion_order=true");
      }
      if (!rs.getString(8).isEmpty()) {
        wrong.add("temp_directory=" + rs.getString(8));
      }
      if (rs.getLong(9) != threads) {
        wrong.add("threads=" + rs.getLong(9));
      }
      if (!wrong.isEmpty()) {
        throw new SQLException("DuckDB hardening not applied: " + String.join(", ", wrong));
      }
    }
  }

  @Override
  public synchronized void close() throws SQLException {
    if (root != null) {
      root.close();
      root = null;
      tables = null;
    }
  }
}
