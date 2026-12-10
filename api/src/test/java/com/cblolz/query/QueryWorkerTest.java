package com.cblolz.query;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assumptions.assumeThat;

import com.cblolz.query.QueryFailedException.Kind;
import com.cblolz.query.WorkerProtocol.Config;
import com.cblolz.query.WorkerProtocol.Ready;
import com.cblolz.query.WorkerProtocol.Request;
import com.cblolz.query.WorkerProtocol.Response;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/**
 * The worker's loop in this process (the app's tests start real workers in SafeQueryExecutorIT).
 */
class QueryWorkerTest {

  private record Run(int exit, List<String> lines) {}

  private static Run run(QueryProperties limits, Object... requests) {
    StringBuilder in = new StringBuilder(WorkerProtocol.write(Config.of(limits))).append('\n');
    for (Object request : requests) {
      in.append(request instanceof String s ? s : WorkerProtocol.write(request)).append('\n');
    }
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    int exit =
        QueryWorker.run(
            new ByteArrayInputStream(in.toString().getBytes(StandardCharsets.UTF_8)), out);
    return new Run(exit, out.toString(StandardCharsets.UTF_8).lines().toList());
  }

  @Test
  void reportsReadyWithTheSchemaThenAnswersEachRequest() throws IOException {
    Run run =
        run(
            QueryTestSupport.limits(),
            new Request(1, "SELECT count(*) AS n FROM games"),
            new Request(2, "SELECT getenv('HOME')"),
            new Request(3, "SELECT CAST('x' AS INTEGER)"));

    assertThat(run.exit()).isZero();
    Ready ready = WorkerProtocol.read(run.lines().get(0), Ready.class);
    assertThat(ready.ready()).isTrue();
    assertThat(ready.pid()).isEqualTo(ProcessHandle.current().pid());
    assertThat(ready.schema().tables()).hasSize(11);
    assertThat(ready.credentials()).isEqualTo(ProcessCredentials.self());

    List<Response> responses = new ArrayList<>();
    for (String line : run.lines().subList(1, run.lines().size())) {
      responses.add(WorkerProtocol.read(line, Response.class));
    }
    responses.sort(Comparator.comparingLong(Response::id));
    assertThat(responses).extracting(Response::id).containsExactly(1L, 2L, 3L);
    assertThat(((Number) responses.get(0).result().rows().get(0).get(0)).longValue()).isOne();
    assertThat(responses.get(1).error().rejected()).isTrue();
    assertThat(responses.get(2).error().kind()).isEqualTo(Kind.ERROR);
    assertThat(responses).allSatisfy(r -> assertThat(r.peakRssKb()).isPositive());
  }

  @Test
  void saysWhenTheDatabaseCannotBeOpened() throws IOException {
    Run run =
        run(
            QueryTestSupport.limits(
                Path.of("does/not/exist.duckdb"), Duration.ofSeconds(1), 1, Duration.ZERO));

    assertThat(run.exit()).isEqualTo(1);
    Ready ready = WorkerProtocol.read(run.lines().get(0), Ready.class);
    assertThat(ready.ready()).isFalse();
    assertThat(ready.detail()).doesNotContain("does/not/exist");
  }

  @Test
  void stopsOnABadConfigOrRequest() {
    assertThat(QueryWorker.run(new ByteArrayInputStream(new byte[0]), new ByteArrayOutputStream()))
        .isEqualTo(2);
    assertThat(
            QueryWorker.run(
                new ByteArrayInputStream("not json\n".getBytes(StandardCharsets.UTF_8)),
                new ByteArrayOutputStream()))
        .isEqualTo(2);
    assertThat(run(QueryTestSupport.limits(), "not json").exit()).isEqualTo(2);
  }

  /** A killed worker would otherwise leave DuckDB's ~70 MB native library in the temp directory. */
  @Test
  void deletesTheNativeLibraryDuckDbExtractedOnceItIsLoaded() throws IOException {
    assumeThat(Path.of("/proc/self/maps")).exists();
    run(QueryTestSupport.limits(), new Request(1, "SELECT 1"));

    List<String> mapped;
    try (Stream<String> maps = Files.lines(Path.of("/proc/self/maps"))) {
      mapped = maps.filter(line -> line.contains(QueryWorker.DUCKDB_LIBRARY)).toList();
    }
    // Still loaded (mapped), but its file is gone.
    assertThat(mapped).isNotEmpty().allSatisfy(line -> assertThat(line).endsWith("(deleted)"));
  }

  @Test
  void reportsItsOwnLimitsFromProc() {
    // Unlimited in the test JVM (-1), or a number if the shell that started Maven set one.
    assertThat(QueryWorker.dataLimitBytes()).isGreaterThanOrEqualTo(-1);
    assertThat(QueryWorker.peakRssKb()).isPositive();
  }
}
