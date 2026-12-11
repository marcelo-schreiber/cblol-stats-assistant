package com.cblolz.query;

import com.cblolz.query.QueryFailedException.Kind;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import org.springframework.util.unit.DataSize;

/**
 * Messages between the app and the worker process: one JSON object per line, over the worker's
 * stdin (config, then requests) and stdout (ready, then responses). Lines are read with a size cap,
 * so a misbehaving worker cannot make the app read without bound.
 */
final class WorkerProtocol {

  static final ObjectMapper JSON =
      JsonMapper.builder()
          // DECIMAL values keep their digits across the process boundary.
          .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
          .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
          .build();

  /** Characters of an error detail that reach the LLM, in the worker and again in the app. */
  static final int MAX_DETAIL_CHARS = 500;

  private WorkerProtocol() {}

  /**
   * Text that came from the worker or from DuckDB, made safe to log or to send to the LLM: on one
   * line (line breaks become {@code ⏎}, other control characters, ESC included, {@code ?}), so it
   * cannot forge log lines (RT-017), and at most {@code max} characters (RT-015).
   */
  static String oneLine(String text, int max) {
    if (text == null) {
      return null;
    }
    StringBuilder out = new StringBuilder(Math.min(text.length(), max + 1));
    int i = 0;
    for (; i < text.length() && out.length() < max; i++) {
      char c = text.charAt(i);
      if (c == '\n') {
        out.append('⏎');
      } else if (c == '\r') {
        continue;
      } else {
        out.append(Character.isISOControl(c) ? '?' : c);
      }
    }
    return i < text.length() ? out + "…" : out.toString();
  }

  /** First line to the worker: the limits the engine needs. */
  record Config(
      String database,
      int maxRows,
      int maxCellChars,
      int maxListElements,
      int maxResponseBytes,
      long timeoutMillis,
      String memoryLimit,
      int threads,
      int maxSqlLength,
      int maxDepth,
      int maxConcurrent) {

    static Config of(QueryProperties p) {
      return new Config(
          p.database().toAbsolutePath().toString(),
          p.maxRows(),
          p.maxCellChars(),
          p.maxListElements(),
          p.maxResponseBytes(),
          p.timeout().toMillis(),
          p.memoryLimit(),
          p.threads(),
          p.maxSqlLength(),
          p.maxDepth(),
          p.maxConcurrent());
    }

    /** The worker's own view: slots and process limits belong to the app, not to the worker. */
    QueryProperties toProperties() {
      return new QueryProperties(
          Path.of(database),
          maxRows,
          maxCellChars,
          maxListElements,
          maxResponseBytes,
          Duration.ofMillis(timeoutMillis),
          memoryLimit,
          threads,
          maxSqlLength,
          maxDepth,
          maxConcurrent,
          Duration.ZERO,
          new QueryProperties.Worker(
              DataSize.ofMegabytes(256),
              DataSize.ofMegabytes(64),
              Duration.ofSeconds(1),
              Duration.ZERO,
              false));
    }
  }

  /**
   * First line from the worker: the database opened (with its schema), or why not, who the worker
   * runs as and the class data archives it mapped (only logged).
   */
  record Ready(
      boolean ready,
      long pid,
      long dataLimitBytes,
      ProcessCredentials credentials,
      DatabaseSchema schema,
      String detail,
      String classData) {}

  record Request(long id, String sql) {}

  /** Exactly one of {@code result} and {@code error}. */
  record Response(long id, QueryResult result, Failure error, long peakRssKb) {}

  /** A {@link QueryException} on the wire: its problems as codes and arguments. */
  record Failure(boolean rejected, Kind kind, List<QueryProblem> problems) {

    static Failure of(QueryException e) {
      return switch (e) {
        case QueryRejectedException r -> new Failure(true, null, r.problems());
        case QueryFailedException f -> new Failure(false, f.kind(), f.problems());
      };
    }

    /**
     * In the app: whatever the worker sent, each problem is rebuilt ({@link QueryProblem} keeps
     * every argument on one line and capped, and refuses a wrong count) and at most {@link
     * QueryException#MAX_PROBLEMS} are kept; a code the app does not know fails the whole line.
     */
    QueryException toException() {
      List<QueryProblem> safe =
          problems == null
              ? List.of()
              : problems.stream()
                  .filter(java.util.Objects::nonNull)
                  .limit(QueryException.MAX_PROBLEMS)
                  .map(p -> new QueryProblem(p.code(), p.args()))
                  .toList();
      return rejected
          ? new QueryRejectedException(safe)
          : new QueryFailedException(kind == null ? Kind.ERROR : kind, safe, null);
    }
  }

  static String write(Object message) {
    try {
      return JSON.writeValueAsString(message);
    } catch (JsonProcessingException e) {
      throw new IllegalStateException("Cannot serialize " + message.getClass().getSimpleName(), e);
    }
  }

  static <T> T read(String line, Class<T> type) throws JsonProcessingException {
    return JSON.readValue(line, type);
  }

  /**
   * One line (without the newline), or null at the end of the stream.
   *
   * @throws IOException if the line passes {@code maxBytes}
   */
  static String readLine(InputStream in, int maxBytes) throws IOException {
    ByteArrayOutputStream line = new ByteArrayOutputStream(256);
    int b;
    while ((b = in.read()) != -1) {
      if (b == '\n') {
        return line.toString(StandardCharsets.UTF_8);
      }
      if (line.size() == maxBytes) {
        throw new IOException("Line longer than " + maxBytes + " bytes");
      }
      line.write(b);
    }
    return line.size() == 0 ? null : line.toString(StandardCharsets.UTF_8);
  }
}
