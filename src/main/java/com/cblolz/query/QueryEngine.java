package com.cblolz.query;

import com.cblolz.query.QueryFailedException.Kind;
import com.cblolz.query.QueryResult.Column;
import com.cblolz.query.QueryResult.Truncation;
import java.nio.charset.StandardCharsets;
import java.sql.Array;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.temporal.TemporalAccessor;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Runs generated SQL in the current process. In order: validates the SQL and takes its canonical
 * form; reads the column types; wraps it so DuckDB itself cuts long texts and lists and returns at
 * most {@code max-rows + 1} rows; validates the wrapped SQL again (what runs is exactly what was
 * checked); runs it with a statement timeout on a read-only, locked-down connection; and stops
 * reading when the response passes {@code max-response-bytes}.
 *
 * <p>No memory isolation: DuckDB's memory_limit does not cover every allocation, so one query can
 * take the whole process down. The app runs this only inside the worker process ({@link
 * QueryWorker}), behind {@link SafeQueryExecutor}; tests use it directly.
 */
public final class QueryEngine implements SqlExecutor {

  private static final Logger log = LoggerFactory.getLogger(QueryEngine.class);

  /** Types returned as they are: small and JSON-friendly. */
  private static final Pattern PLAIN_TYPE =
      Pattern.compile(
          "BOOLEAN|U?TINYINT|U?SMALLINT|U?INTEGER|U?BIGINT|U?HUGEINT|FLOAT|DOUBLE|DECIMAL\\(.*\\)"
              + "|DATE|TIME|TIME WITH TIME ZONE|TIMESTAMP.*|INTERVAL|UUID");

  /**
   * Absolute Unix paths in DuckDB messages (database file, home directory); not inside URLs ({@code
   * https://...}) or relative paths ({@code ../x}).
   */
  /** Characters kept of each quoted value in an error message (RT-015). */
  static final int MAX_LITERAL_CHARS = 60;

  /** Characters of a DuckDB message in the worker's log (stderr, forwarded by the app). */
  static final int MAX_LOG_DETAIL_CHARS = 2000;

  private static final Pattern ABSOLUTE_PATH =
      Pattern.compile("(?<![\\w.:/~])/(?:[\\w.@-]+/)*[\\w.@-]+");

  /** Where DuckDB's advice starts: "SET memory_limit", links. The model must not follow it. */
  private static final Pattern ADVICE =
      Pattern.compile("\\s*(Possible solutions:|See also|For more information).*", Pattern.DOTALL);

  /** A SET statement in DuckDB's advice ("or SET error_on_division_by_zero=false ..."). */
  private static final Pattern SET_STATEMENT = Pattern.compile("\\bSET\\b");

  /** "(81.1 MiB/122.0 MiB used)": reveals the memory limit. */
  private static final Pattern MEMORY_USE =
      Pattern.compile("\\s*\\([\\d.]+ \\w+/[\\d.]+ \\w+ used\\)");

  static final String MEMORY_DETAIL =
      "A consulta usou memória demais e foi interrompida. Agregue ou filtre antes e não repita"
          + " textos ou listas grandes (string_agg, list) dentro de outras expressões.";

  private final ReadOnlyDatabase database;
  private final SqlValidator validator;
  private final QueryProperties limits;

  public QueryEngine(ReadOnlyDatabase database, SqlValidator validator, QueryProperties limits) {
    this.database = database;
    this.validator = validator;
    this.limits = limits;
  }

  @Override
  public QueryResult run(String sql) {
    try (Connection connection = connect()) {
      String canonical = validator.validate(connection, sql, database.tables());
      List<Column> columns = columns(connection, canonical);
      String wrapped =
          validator.validateWrapped(connection, wrap(canonical, columns), database.tables());
      return execute(connection, wrapped, columns);
    } catch (QueryRejectedException e) {
      log.warn(
          "Query rejected: {} | sql: {}",
          WorkerProtocol.oneLine(e.detailForModel(), MAX_LOG_DETAIL_CHARS),
          abbreviate(sql));
      throw e;
    } catch (SQLException e) {
      throw failure(e, sql);
    }
  }

  @Override
  public DatabaseSchema schema() {
    try {
      return database.schema();
    } catch (SQLException e) {
      log.error("Cannot read the schema: {}", e.getMessage());
      throw new QueryFailedException(Kind.UNAVAILABLE, "O banco de dados não está disponível.", e);
    }
  }

  private Connection connect() {
    try {
      return database.connect();
    } catch (SQLException e) {
      log.error("Cannot open the database: {}", e.getMessage());
      throw new QueryFailedException(Kind.UNAVAILABLE, "O banco de dados não está disponível.", e);
    }
  }

  /** Column names (duplicates kept) and types, from preparing the query (nothing runs). */
  private static List<Column> columns(Connection connection, String sql) throws SQLException {
    try (PreparedStatement statement = connection.prepareStatement(sql)) {
      ResultSetMetaData meta = statement.getMetaData();
      List<Column> columns = new ArrayList<>();
      for (int i = 1; i <= meta.getColumnCount(); i++) {
        columns.add(new Column(meta.getColumnLabel(i), meta.getColumnTypeName(i)));
      }
      return columns;
    }
  }

  /**
   * Positional aliases (q(c1, c2...)) so duplicate column names still work, and per-type cuts so a
   * giant text or list never leaves DuckDB.
   */
  String wrap(String canonical, List<Column> columns) {
    int cell = limits.maxCellChars() + 1;
    int list = limits.maxListElements() + 1;
    List<String> aliases = new ArrayList<>();
    List<String> projections = new ArrayList<>();
    for (int i = 0; i < columns.size(); i++) {
      String alias = "c" + (i + 1);
      aliases.add(alias);
      String type = columns.get(i).type().toUpperCase(Locale.ROOT);
      String expression;
      if (PLAIN_TYPE.matcher(type).matches()) {
        expression = "q." + alias;
      } else if ("VARCHAR".equals(type)) {
        expression = "left(q.%s, %d)".formatted(alias, cell);
      } else if (type.endsWith("[]")
          && PLAIN_TYPE.matcher(type.substring(0, type.length() - 2)).matches()) {
        expression = "list_slice(q.%s, 1, %d)".formatted(alias, list);
      } else {
        expression = "left(CAST(q.%s AS VARCHAR), %d)".formatted(alias, cell);
      }
      projections.add(expression + " AS " + alias);
    }
    return "SELECT %s FROM (%s\n) AS q(%s) LIMIT %d"
        .formatted(
            String.join(", ", projections),
            canonical,
            String.join(", ", aliases),
            limits.maxRows() + 1);
  }

  private QueryResult execute(Connection connection, String sql, List<Column> columns)
      throws SQLException {
    Set<Truncation> truncations = EnumSet.noneOf(Truncation.class);
    List<List<Object>> rows = new ArrayList<>();
    long bytes = 0;
    try (Statement statement = connection.createStatement()) {
      statement.setQueryTimeout((int) Math.max(1, Math.ceil(limits.timeout().toMillis() / 1000.0)));
      try (ResultSet rs = statement.executeQuery(sql)) {
        while (rs.next()) {
          if (rows.size() == limits.maxRows()) {
            truncations.add(Truncation.ROWS);
            break;
          }
          List<Object> row = new ArrayList<>(columns.size());
          long rowBytes = 0;
          for (int i = 1; i <= columns.size(); i++) {
            Object value = value(rs.getObject(i), truncations);
            rowBytes += size(value);
            row.add(value);
          }
          if (bytes + rowBytes > limits.maxResponseBytes()) {
            truncations.add(Truncation.RESPONSE_SIZE);
            break;
          }
          bytes += rowBytes;
          rows.add(row);
        }
      }
    }
    return new QueryResult(columns, rows, truncations);
  }

  /** JSON-friendly value, with the cell limits applied (DuckDB already cut to limit + 1). */
  private Object value(Object raw, Set<Truncation> truncations) throws SQLException {
    return switch (raw) {
      case null -> null;
      case Boolean b -> b;
      case Number n -> n;
      case String s -> text(s, truncations);
      case Timestamp t -> t.toLocalDateTime().toString();
      case java.sql.Date d -> d.toLocalDate().toString();
      case TemporalAccessor t -> t.toString();
      case Array array -> {
        Object[] elements = (Object[]) array.getArray();
        List<Object> list = new ArrayList<>();
        for (Object element : elements) {
          if (list.size() == limits.maxListElements()) {
            truncations.add(Truncation.LIST);
            break;
          }
          list.add(value(element, truncations));
        }
        yield list;
      }
      default -> text(raw.toString(), truncations);
    };
  }

  private String text(String value, Set<Truncation> truncations) {
    if (value.length() <= limits.maxCellChars()) {
      return value;
    }
    truncations.add(Truncation.CELL_TEXT);
    return value.substring(0, limits.maxCellChars()) + "…";
  }

  private static long size(Object value) {
    return switch (value) {
      case null -> 4;
      case String s -> s.getBytes(StandardCharsets.UTF_8).length + 2L;
      case List<?> list -> 2 + list.stream().mapToLong(QueryEngine::size).sum() + list.size();
      default -> value.toString().length();
    };
  }

  private QueryFailedException failure(SQLException e, String sql) {
    String message = String.valueOf(e.getMessage());
    Kind kind;
    String detail;
    if (message.contains("INTERRUPT") || message.contains("Interrupted")) {
      kind = Kind.TIMEOUT;
      detail = timeoutDetail(limits.timeout());
    } else if (message.contains("Out of Memory") || message.contains("bad allocation")) {
      kind = Kind.MEMORY;
      detail = MEMORY_DETAIL;
    } else if (!database.alive()) {
      // A fatal DuckDB error invalidates the instance: every later query would fail too. The
      // worker answering UNAVAILABLE is replaced by the app; in this process, the database is
      // opened again at the next query.
      log.error(
          "The database stopped working after a query: {}",
          WorkerProtocol.oneLine(message, MAX_LOG_DETAIL_CHARS));
      return new QueryFailedException(Kind.UNAVAILABLE, "O banco de dados não está disponível.", e);
    } else {
      kind = Kind.ERROR;
      detail = sanitize(message);
    }
    // DuckDB's message can repeat values the query built (megabytes) and contain line breaks that
    // would forge log lines (RT-015, RT-017).
    log.warn(
        "Query failed ({}): {} | sql: {}",
        kind,
        WorkerProtocol.oneLine(message, MAX_LOG_DETAIL_CHARS),
        abbreviate(sql));
    return new QueryFailedException(kind, detail, e);
  }

  static String timeoutDetail(java.time.Duration timeout) {
    return "A consulta passou de %d s e foi interrompida.".formatted(timeout.toSeconds());
  }

  /**
   * Error text for the LLM: first lines only (not the internal wrapper), without DuckDB's advice
   * (links, "SET ..." suggestions the model would try), memory figures or absolute paths, and
   * short. A message can quote a value the query built, megabytes long ("Could not convert string
   * '...'"): every quoted literal is cut, and the whole text too, before it costs LLM tokens for
   * nothing (RT-015).
   */
  static String sanitize(String message) {
    String shortened = shortenLiterals(message, MAX_LITERAL_CHARS);
    // The regular expressions below then run on a few KB at most.
    if (shortened.length() > 16 * 1024) {
      shortened = shortened.substring(0, 16 * 1024);
    }
    String text =
        shortened
            .lines()
            .takeWhile(line -> !line.startsWith("LINE "))
            .collect(Collectors.joining(" "));
    text = ADVICE.matcher(text).replaceAll("");
    text = dropFromSetAdvice(text);
    text = MEMORY_USE.matcher(text).replaceAll("");
    text = ABSOLUTE_PATH.matcher(text).replaceAll("<caminho>").replaceAll("\\s+", " ").strip();
    return WorkerProtocol.oneLine(text, WorkerProtocol.MAX_DETAIL_CHARS);
  }

  /** Cuts each text between single quotes to {@code max} characters, closing it with "…'". */
  static String shortenLiterals(String text, int max) {
    StringBuilder out = new StringBuilder(Math.min(text.length(), 4 * 1024));
    int inside = -1;
    for (int i = 0; i < text.length(); i++) {
      char c = text.charAt(i);
      if (c == '\'') {
        if (inside > max) {
          out.append('…');
        }
        inside = inside < 0 ? 0 : -1;
        out.append(c);
      } else if (inside < 0) {
        out.append(c);
      } else if (inside++ < max) {
        out.append(c);
      }
    }
    if (inside > max) {
      out.append('…');
    }
    return out.toString();
  }

  /** Cuts the text at the start of the sentence that suggests a SET statement. */
  private static String dropFromSetAdvice(String text) {
    var matcher = SET_STATEMENT.matcher(text);
    if (!matcher.find()) {
      return text;
    }
    int sentence =
        Math.max(text.lastIndexOf(". ", matcher.start()), text.lastIndexOf("! ", matcher.start()));
    return sentence >= 0 ? text.substring(0, sentence + 1) : text.substring(0, matcher.start());
  }

  static String abbreviate(String sql) {
    String flat = sql == null ? "" : sql.replaceAll("\\s+", " ");
    return flat.length() <= 500 ? flat : flat.substring(0, 500) + "…";
  }
}
