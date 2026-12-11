package com.cblolz.query;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.cblolz.analyst.QueryFeedback;
import com.cblolz.query.QueryFailedException.Kind;
import com.cblolz.query.QueryResult.Column;
import com.cblolz.query.QueryResult.Truncation;
import com.cblolz.query.WorkerProtocol.Config;
import com.cblolz.query.WorkerProtocol.Failure;
import com.cblolz.query.WorkerProtocol.Response;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** Messages between the app and the worker: lines, results, errors and the config. */
class WorkerProtocolTest {

  private static InputStream bytes(String text) {
    return new ByteArrayInputStream(text.getBytes(StandardCharsets.UTF_8));
  }

  @Test
  void readsLinesUntilTheEnd() throws IOException {
    InputStream in = bytes("{\"a\":1}\nção\nlast");

    assertThat(WorkerProtocol.readLine(in, 100)).isEqualTo("{\"a\":1}");
    assertThat(WorkerProtocol.readLine(in, 100)).isEqualTo("ção");
    assertThat(WorkerProtocol.readLine(in, 100)).isEqualTo("last");
    assertThat(WorkerProtocol.readLine(in, 100)).isNull();
  }

  @Test
  void refusesALineLongerThanTheCap() {
    byte[] line = new byte[101];
    Arrays.fill(line, (byte) 'x');

    assertThatThrownBy(() -> WorkerProtocol.readLine(new ByteArrayInputStream(line), 100))
        .isInstanceOf(IOException.class)
        .hasMessageContaining("100");
  }

  @Test
  void resultsKeepTheirValuesAcrossTheProcesses() throws IOException {
    QueryResult result =
        new QueryResult(
            List.of(new Column("n", "BIGINT"), new Column("d", "DECIMAL(18,3)")),
            List.of(
                Arrays.asList(1L, new BigDecimal("12.345"), "texto", true, null, List.of(1, 2))),
            Set.of(Truncation.ROWS));

    Response back =
        WorkerProtocol.read(
            WorkerProtocol.write(new Response(7, result, null, 1234)), Response.class);

    assertThat(back.id()).isEqualTo(7);
    assertThat(back.peakRssKb()).isEqualTo(1234);
    assertThat(back.result().columns()).isEqualTo(result.columns());
    assertThat(back.result().truncations()).containsExactly(Truncation.ROWS);
    List<Object> row = back.result().rows().get(0);
    assertThat(((Number) row.get(0)).longValue()).isEqualTo(1L);
    assertThat(row.get(1)).isEqualTo(new BigDecimal("12.345"));
    assertThat(row.subList(2, 6)).containsExactly("texto", true, null, List.of(1, 2));
  }

  @Test
  void errorsKeepTheirKindAndProblems() throws IOException {
    Failure rejected =
        Failure.of(
            new QueryRejectedException(
                List.of(
                    QueryProblem.of(QueryProblem.Code.TABLE, "x"),
                    QueryProblem.of(QueryProblem.Code.FUNCTION, "getenv"))));
    Failure failed =
        Failure.of(
            new QueryFailedException(Kind.MEMORY, QueryProblem.of(QueryProblem.Code.MEMORY), null));

    QueryException r =
        WorkerProtocol.read(WorkerProtocol.write(rejected), Failure.class).toException();
    QueryException f =
        WorkerProtocol.read(WorkerProtocol.write(failed), Failure.class).toException();

    assertThat(r).isInstanceOf(QueryRejectedException.class);
    assertThat(r.problems())
        .containsExactly(
            QueryProblem.of(QueryProblem.Code.TABLE, "x"),
            QueryProblem.of(QueryProblem.Code.FUNCTION, "getenv"));
    assertThat(f)
        .isInstanceOfSatisfying(
            QueryFailedException.class, e -> assertThat(e.kind()).isEqualTo(Kind.MEMORY));
    assertThat(f.problems()).containsExactly(QueryProblem.of(QueryProblem.Code.MEMORY));
    assertThat(new Failure(false, null, List.of()).toException())
        .isInstanceOfSatisfying(
            QueryFailedException.class, e -> assertThat(e.kind()).isEqualTo(Kind.ERROR));
  }

  /** The worker cannot send a code the app does not know, or a code with the wrong arguments. */
  @Test
  void aFailureWithAnUnknownCodeOrWrongArgumentsIsNotRead() {
    assertThatThrownBy(() ->
            WorkerProtocol.read(
                "{\"rejected\":true,\"problems\":[{\"code\":\"NEW_THING\",\"args\":[]}]}",
                Failure.class))
        .isInstanceOf(IOException.class);
    assertThatThrownBy(() ->
            WorkerProtocol.read(
                "{\"rejected\":true,\"problems\":[{\"code\":\"TABLE\",\"args\":[]}]}",
                Failure.class))
        .isInstanceOf(IOException.class);
  }

  @Test
  void theConfigCarriesTheEngineLimits() throws IOException {
    QueryProperties limits = QueryTestSupport.limits();

    QueryProperties back =
        WorkerProtocol.read(WorkerProtocol.write(Config.of(limits)), Config.class).toProperties();

    assertThat(back.database()).isEqualTo(limits.database().toAbsolutePath());
    assertThat(back)
        .usingRecursiveComparison()
        .comparingOnlyFields(
            "maxRows",
            "maxCellChars",
            "maxListElements",
            "maxResponseBytes",
            "timeout",
            "memoryLimit",
            "threads",
            "maxSqlLength",
            "maxDepth",
            "maxConcurrent")
        .isEqualTo(limits);
  }

  /** RT-017: text from the worker or DuckDB cannot start a new log line. */
  @Test
  void oneLineKeepsTextOnOneLineAndShort() {
    assertThat(WorkerProtocol.oneLine("a\r\nERROR forged\u001b[31m", 100))
        .isEqualTo("a⏎ERROR forged?[31m");
    assertThat(WorkerProtocol.oneLine("abcdef", 3)).isEqualTo("abc…");
    assertThat(WorkerProtocol.oneLine("abc", 3)).isEqualTo("abc");
    assertThat(WorkerProtocol.oneLine(null, 3)).isNull();
  }

  /** RT-015: the app caps a failure again, whatever the worker sends. */
  @Test
  void failuresFromTheWorkerAreCappedInTheApp() {
    String huge = "y".repeat(1_000_000) + "\nERROR forged";
    List<QueryProblem> many = new java.util.ArrayList<>();
    for (int i = 0; i < 1000; i++) {
      many.add(new QueryProblem(QueryProblem.Code.DUCKDB, List.of(huge + i)));
    }
    for (Failure failure :
        List.of(new Failure(true, null, many), new Failure(false, Kind.ERROR, many))) {
      QueryException e = failure.toException();
      assertThat(e.problems()).hasSizeLessThanOrEqualTo(QueryException.MAX_PROBLEMS);
      for (QueryProblem problem : e.problems()) {
        assertThat(problem.arg(0))
            .hasSizeLessThanOrEqualTo(WorkerProtocol.MAX_DETAIL_CHARS + 1)
            .doesNotContain("\n");
      }
      assertThat(QueryFeedback.forModel(e)).hasSizeLessThanOrEqualTo(501).doesNotContain("\n");
    }
  }
}
