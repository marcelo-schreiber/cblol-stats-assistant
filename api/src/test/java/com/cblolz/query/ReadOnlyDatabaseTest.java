package com.cblolz.query;

import static com.cblolz.query.QueryTestSupport.limits;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import org.duckdb.DuckDBConnection;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** The locked-down DuckDB instance: settings checked at open, inherited, locked; reopening. */
class ReadOnlyDatabaseTest {

  private final ReadOnlyDatabase database = new ReadOnlyDatabase(limits());

  @AfterEach
  void close() throws Exception {
    database.close();
  }

  @Test
  void everyConnectionGetsTheLockedDownSettings() throws Exception {
    try (Connection connection = database.connect();
        Statement statement = connection.createStatement();
        ResultSet rs =
            statement.executeQuery(
                "SELECT current_setting('access_mode'), current_setting('enable_external_access'),"
                    + " current_setting('max_expression_depth'),"
                    + " current_setting('preserve_insertion_order'),"
                    + " current_setting('lock_configuration')")) {
      assertThat(rs.next()).isTrue();
      assertThat(rs.getString(1)).isEqualToIgnoringCase("read_only");
      assertThat(rs.getBoolean(2)).isFalse();
      assertThat(rs.getLong(3)).isEqualTo(ReadOnlyDatabase.MAX_EXPRESSION_DEPTH);
      assertThat(rs.getBoolean(4)).isFalse();
      assertThat(rs.getBoolean(5)).isTrue();
    }
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "SET max_expression_depth = 1000",
        "RESET max_expression_depth",
        "SET GLOBAL max_expression_depth = 1000",
        "SET preserve_insertion_order = true",
        "SET enable_external_access = true"
      })
  void theSettingsCannotBeChanged(String sql) throws Exception {
    try (Connection connection = database.connect();
        Statement statement = connection.createStatement()) {
      assertThatThrownBy(() -> statement.execute(sql)).hasMessageContaining("locked");
    }
  }

  /** Deeper than max_expression_depth fails in DuckDB's parser, before any native stack trouble. */
  @Test
  void aDeeplyNestedExpressionFailsInTheParser() throws Exception {
    String deep = "SELECT " + "(".repeat(5_000) + "1" + ")".repeat(5_000);
    try (Connection connection = database.connect();
        Statement statement = connection.createStatement()) {
      assertThatThrownBy(() -> statement.executeQuery(deep))
          .isInstanceOf(SQLException.class)
          .hasMessageContaining("Max expression depth limit of 100");
    }
  }

  /** A driver that renames or ignores a setting must not open the database unprotected. */
  @Test
  void theHardeningCheckRefusesAnInstanceWithDuckDbDefaults() throws Exception {
    try (Connection connection = DriverManager.getConnection("jdbc:duckdb:");
        Statement statement = connection.createStatement()) {
      assertThatThrownBy(() -> ReadOnlyDatabase.checkHardening(statement, 1))
          .isInstanceOf(SQLException.class)
          .hasMessageContaining("access_mode=")
          .hasMessageContaining("enable_external_access=true")
          .hasMessageContaining("lock_configuration=false")
          .hasMessageContaining("max_expression_depth=1000")
          .hasMessageContaining("preserve_insertion_order=true");
    }
  }

  @Test
  void aBrokenRootConnectionIsOpenedAgain() throws Exception {
    database.tables();
    breakRoot();

    try (Connection connection = database.connect();
        Statement statement = connection.createStatement();
        ResultSet rs = statement.executeQuery("SELECT count(*) FROM games")) {
      assertThat(rs.next()).isTrue();
      assertThat(rs.getLong(1)).isPositive();
    }
    assertThat(database.tables()).contains("games");
  }

  @Test
  void aliveSaysWhetherTheOpenInstanceStillAnswers() throws Exception {
    assertThat(database.alive()).as("nothing open yet").isFalse();
    database.tables();
    assertThat(database.alive()).isTrue();

    breakRoot();

    assertThat(database.alive()).isFalse();
    assertThat(database.tables()).as("opened again").contains("games");
    assertThat(database.alive()).isTrue();
  }

  /** Closes the root connection behind the object's back, as a dead DuckDB instance would. */
  private void breakRoot() throws Exception {
    var field = ReadOnlyDatabase.class.getDeclaredField("root");
    field.setAccessible(true);
    ((DuckDBConnection) field.get(database)).close();
  }
}
