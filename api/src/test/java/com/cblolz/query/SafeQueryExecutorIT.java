package com.cblolz.query;

import static com.cblolz.query.QueryTestSupport.limits;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assumptions.assumeThat;

import com.cblolz.TestDatabase;
import com.cblolz.analyst.QueryFeedback;
import com.cblolz.query.QueryFailedException.Kind;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The executor as the app runs it: queries in a separate worker JVM, capped by the operating
 * system. Covers the red-team findings that only process isolation fixes (RT-001 memory outside
 * DuckDB's memory_limit, RT-003/RT-004 time outside the statement timeout).
 */
class SafeQueryExecutorIT {

  /** 370^4 = 18.7 billion rows. */
  private static final String SLOW =
      "SELECT count(*) FROM player_frames a, player_frames b, player_frames c, player_frames d";

  /**
   * RT-001 at the fixture's scale: a 0.6 MB string_agg (tracked, far below memory_limit) copied
   * into each of 2,000 rows of one vector, which DuckDB does not count: ~1.2 GB without the cap.
   * Under the cap, malloc fails and DuckDB turns it into an error (the worker may also just die).
   */
  private static final String MEMORY_BOMB =
      "WITH t AS (SELECT string_agg(a.role, '') AS s FROM player_frames a, player_frames b),"
          + " g AS MATERIALIZED (SELECT a.role FROM player_frames a, player_frames b LIMIT 2000)"
          + " SELECT sum(length(t.s || g.role)) FROM t, g";

  private final List<SafeQueryExecutor> started = new ArrayList<>();

  @BeforeAll
  static void linuxOnly() {
    assumeThat(Path.of("/bin/sh")).isExecutable();
    assumeThat(Path.of("/proc/self/limits")).exists();
  }

  @AfterEach
  void stopWorkers() {
    started.forEach(SafeQueryExecutor::close);
  }

  private SafeQueryExecutor executor(QueryProperties limits) {
    SafeQueryExecutor executor = new SafeQueryExecutor(limits);
    started.add(executor);
    return executor;
  }

  /** The worker is killed after {@code hardTimeout}, whatever the statement timeout says. */
  private SafeQueryExecutor executor(QueryProperties limits, Duration hardTimeout) {
    SafeQueryExecutor executor =
        new SafeQueryExecutor(
            limits,
            new WorkerProcess(
                limits,
                WorkerCommand.of(limits, System.getProperty("java.class.path")),
                hardTimeout));
    started.add(executor);
    return executor;
  }

  private static String proc(long pid, String file) throws IOException {
    return Files.readString(Path.of("/proc", String.valueOf(pid), file));
  }

  @Test
  void answersFromAWorkerProcessWithNoEnvironmentAndAMemoryCap() throws IOException {
    SafeQueryExecutor executor = executor(limits());

    QueryResult result = executor.run("SELECT count(*) AS n FROM games");

    assertThat(((Number) result.rows().get(0).get(0)).longValue()).isOne();
    assertThat(executor.schema().tables()).hasSize(11);
    long pid = executor.worker().pid().orElseThrow();
    assertThat(pid).isNotEqualTo(ProcessHandle.current().pid());
    // RLIMIT_DATA = worker.memory-limit (256 MB); thread stacks of 256 KB.
    assertThat(proc(pid, "limits"))
        .containsPattern("Max data size\\s+268435456\\s+268435456")
        .containsPattern("Max stack size\\s+262144\\s+262144");
    // Nothing of the app's environment (API keys included) reaches the worker.
    String environment = proc(pid, "environ").replace('\0', '\n');
    assertThat(environment).contains("MALLOC_ARENA_MAX=2").doesNotContain("PATH=", "HOME=");
  }

  /** RT-001: memory DuckDB does not count stops at the cap; the next query gets a new worker. */
  @Test
  void aQueryThatEscapesDuckDbsMemoryLimitStopsAtTheWorkersCap() throws IOException {
    SafeQueryExecutor executor = executor(limits());
    executor.run("SELECT 1");
    long pid = executor.worker().pid().orElseThrow();
    // The cap must be in place before the attack: without it this query takes ~1.4 GB.
    assertThat(proc(pid, "limits")).containsPattern("Max data size\\s+268435456");

    assertThatThrownBy(() -> executor.run(MEMORY_BOMB))
        .isInstanceOfSatisfying(
            QueryFailedException.class,
            e -> {
              assertThat(e.kind()).isEqualTo(Kind.MEMORY);
              assertThat(QueryFeedback.forUser(e)).contains("memória");
              assertThat(QueryFeedback.forModel(e))
                  .contains("memória")
                  .doesNotContain("SET", "MiB");
            });
    // Near the cap the worker may not survive the next query, so it is replaced right away.
    assertThat(((Number) executor.run("SELECT count(*) FROM games").rows().get(0).get(0)))
        .hasToString("1");
    assertThat(executor.worker().starts()).isEqualTo(2);
    assertThat(executor.worker().pid()).isNotEqualTo(OptionalLong.of(pid));
  }

  /**
   * RT-003/RT-004: DuckDB cannot interrupt the planning of a query, so the app has the last word:
   * past its deadline the worker is killed and a new one answers the next query.
   */
  @Test
  void aQueryPastTheHardDeadlineGetsTheWorkerKilled() {
    QueryProperties limits =
        limits(TestDatabase.fixture(), Duration.ofSeconds(30), 2, Duration.ofSeconds(2));
    SafeQueryExecutor executor = executor(limits, Duration.ofSeconds(1));
    executor.run("SELECT 1");
    long first = executor.worker().pid().orElseThrow();
    long start = System.nanoTime();

    assertThatThrownBy(() -> executor.run(SLOW))
        .isInstanceOfSatisfying(
            QueryFailedException.class,
            e -> {
              assertThat(e.kind()).isEqualTo(Kind.TIMEOUT);
              assertThat(QueryFeedback.forModel(e)).contains("30 s");
            });
    assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(4));
    // The killed worker exits (SIGKILL is asynchronous).
    ProcessHandle.of(first).ifPresent(p -> p.onExit().join());
    assertThat(executor.run("SELECT 2 AS again").rows()).hasSize(1);
    assertThat(executor.worker().starts()).isEqualTo(2);
  }

  /**
   * A worker that dies on its own (a crash at the memory cap) fails its queries and is replaced.
   */
  @Test
  void aWorkerThatDiesFailsItsQueriesAsMemoryAndIsReplaced() throws Exception {
    QueryProperties limits =
        limits(TestDatabase.fixture(), Duration.ofSeconds(30), 2, Duration.ofSeconds(2));
    SafeQueryExecutor executor = executor(limits);
    executor.run("SELECT 1");
    ProcessHandle worker = ProcessHandle.of(executor.worker().pid().orElseThrow()).orElseThrow();

    CompletableFuture<QueryFailedException> running = failure(executor, SLOW);
    Thread.sleep(500);
    worker.destroyForcibly();

    QueryFailedException e = running.get();
    assertThat(e.kind()).isEqualTo(Kind.MEMORY);
    assertThat(QueryFeedback.forModel(e))
        .isEqualTo(QueryFeedback.forModel(QueryProblem.of(QueryProblem.Code.WORKER_DIED)));
    assertThat(executor.run("SELECT 3 AS after").rows()).hasSize(1);
    assertThat(executor.worker().starts()).isEqualTo(2);
  }

  @Test
  void aQueryRunningWhenAnotherGetsTheWorkerKilledIsToldToTryAgain() throws Exception {
    QueryProperties limits =
        limits(TestDatabase.fixture(), Duration.ofSeconds(30), 2, Duration.ofSeconds(2));
    SafeQueryExecutor executor = executor(limits, Duration.ofSeconds(2));
    executor.run("SELECT 1");

    CompletableFuture<QueryFailedException> first = failure(executor, SLOW);
    Thread.sleep(700);
    CompletableFuture<QueryFailedException> second = failure(executor, SLOW);

    assertThat(first.get().kind()).isEqualTo(Kind.TIMEOUT);
    assertThat(second.get().kind()).isEqualTo(Kind.BUSY);
    assertThat(QueryFeedback.forModel(second.get()))
        .isEqualTo(QueryFeedback.forModel(QueryProblem.of(QueryProblem.Code.KILLED_BY_OTHER)));
  }

  private static CompletableFuture<QueryFailedException> failure(
      SafeQueryExecutor executor, String sql) {
    return CompletableFuture.supplyAsync(() -> {
      try {
        executor.run(sql);
        throw new AssertionError("expected a failure: " + sql);
      } catch (QueryFailedException e) {
        return e;
      }
    });
  }

  @Test
  void theStatementTimeoutStopsSlowQueriesWithoutKillingTheWorker() {
    SafeQueryExecutor executor =
        executor(limits(TestDatabase.fixture(), Duration.ofSeconds(1), 2, Duration.ofSeconds(2)));
    long start = System.nanoTime();

    assertThatThrownBy(() -> executor.run(SLOW))
        .isInstanceOfSatisfying(
            QueryFailedException.class, e -> assertThat(e.kind()).isEqualTo(Kind.TIMEOUT));
    assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(6));
    assertThat(executor.run("SELECT 1").rows()).hasSize(1);
    assertThat(executor.worker().starts()).isOne();
  }

  @Test
  void aBusyServerSaysSoInsteadOfQueueingForever() throws Exception {
    SafeQueryExecutor executor =
        executor(limits(TestDatabase.fixture(), Duration.ofSeconds(2), 1, Duration.ofMillis(200)));
    executor.run("SELECT 1");
    CompletableFuture<QueryFailedException> slow = failure(executor, SLOW);
    Thread.sleep(500);

    assertThatThrownBy(() -> executor.run("SELECT 1"))
        .isInstanceOfSatisfying(
            QueryFailedException.class,
            e -> {
              assertThat(e.kind()).isEqualTo(Kind.BUSY);
              assertThat(QueryFeedback.forUser(e)).contains("ocupado");
            });
    assertThat(slow.get().kind()).isEqualTo(Kind.TIMEOUT);
    assertThat(executor.run("SELECT 1 AS again").rows()).hasSize(1);
  }

  @Test
  void parallelQueriesGetTheirOwnResults() throws Exception {
    SafeQueryExecutor executor =
        executor(limits(TestDatabase.fixture(), Duration.ofSeconds(5), 2, Duration.ofSeconds(30)));
    try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
      List<CompletableFuture<QueryResult>> results = new ArrayList<>();
      for (int i = 0; i < 12; i++) {
        String sql = "SELECT %d AS n, count(*) AS c FROM player_game_stats".formatted(i);
        results.add(CompletableFuture.supplyAsync(() -> executor.run(sql), pool));
      }
      for (int i = 0; i < results.size(); i++) {
        List<Object> row = results.get(i).get().rows().get(0);
        assertThat(((Number) row.get(0)).intValue()).isEqualTo(i);
        assertThat(((Number) row.get(1)).intValue()).isEqualTo(10);
      }
    }
  }

  @Test
  void rejectionsAndErrorsCrossTheProcessBoundary() {
    SafeQueryExecutor executor = executor(limits());

    assertThatThrownBy(() -> executor.run("SELECT getenv('HOME')"))
        .isInstanceOfSatisfying(
            QueryRejectedException.class,
            e -> assertThat(QueryFeedback.forModel(e)).contains("getenv"));
    assertThatThrownBy(() -> executor.run("SELECT CAST('abc' AS INTEGER) AS n"))
        .isInstanceOfSatisfying(
            QueryFailedException.class,
            e -> {
              assertThat(e.kind()).isEqualTo(Kind.ERROR);
              assertThat(QueryFeedback.forModel(e)).contains("Conversion");
            });
    // Too long or empty: refused in the app, before reaching the worker.
    assertThatThrownBy(() -> executor.run(" ")).isInstanceOf(QueryRejectedException.class);
    assertThatThrownBy(() -> executor.run("SELECT '" + "x".repeat(10_001) + "'"))
        .isInstanceOfSatisfying(
            QueryRejectedException.class,
            e ->
                assertThat(e.problems().stream().map(QueryProblem::code))
                    .contains(QueryProblem.Code.TOO_LONG));
    assertThat(executor.worker().starts()).isOne();
  }

  @Test
  void aMissingDatabaseIsUnavailableAndDoesNotStartAJvmPerQuery() {
    SafeQueryExecutor executor =
        executor(limits(Path.of("does/not/exist.duckdb"), Duration.ofSeconds(1), 1, Duration.ZERO));

    assertThatThrownBy(() -> executor.run("SELECT 1"))
        .isInstanceOfSatisfying(
            QueryFailedException.class,
            e -> {
              assertThat(e.kind()).isEqualTo(Kind.UNAVAILABLE);
              assertThat(QueryFeedback.forModel(e)).doesNotContain("does/not/exist");
            });
    long start = System.nanoTime();
    assertThatThrownBy(executor::schema).isInstanceOf(QueryFailedException.class);
    assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofMillis(200));
    assertThat(executor.worker().starts()).isZero();
  }

  /** GET /api/status reads this: it follows the worker's life and never starts one itself. */
  @Test
  void theWorkerStateFollowsItsLifeWithoutStartingIt() throws Exception {
    SafeQueryExecutor executor = executor(limits());
    assertThat(executor.workerState()).isEqualTo(SafeQueryExecutor.WorkerState.STARTING);
    assertThat(executor.worker().starts()).isZero();

    Thread warmUp = Thread.ofVirtual().start(executor::warmUp);
    warmUp.join();
    assertThat(executor.workerState()).isEqualTo(SafeQueryExecutor.WorkerState.READY);

    ProcessHandle.of(executor.worker().pid().orElseThrow()).orElseThrow().destroyForcibly();
    long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
    // starts() counts a start when it begins: wait for the replacement to be ready too.
    while ((executor.worker().starts() < 2
            || executor.workerState() != SafeQueryExecutor.WorkerState.READY)
        && System.nanoTime() < deadline) {
      assertThat(executor.workerState()).isNotEqualTo(SafeQueryExecutor.WorkerState.UNAVAILABLE);
      Thread.sleep(20);
    }
    assertThat(executor.worker().starts()).isEqualTo(2);
    assertThat(executor.workerState()).isEqualTo(SafeQueryExecutor.WorkerState.READY);

    executor.close();
    assertThat(executor.workerState()).isEqualTo(SafeQueryExecutor.WorkerState.UNAVAILABLE);
  }

  @Test
  void aWorkerThatDidNotStartIsUnavailable() {
    SafeQueryExecutor executor =
        executor(limits(Path.of("does/not/exist.duckdb"), Duration.ofSeconds(1), 1, Duration.ZERO));
    executor.warmUp();

    assertThat(executor.workerState()).isEqualTo(SafeQueryExecutor.WorkerState.UNAVAILABLE);
    assertThat(executor.worker().starts()).isZero();
  }

  @Test
  void closingStopsTheWorker() throws Exception {
    SafeQueryExecutor executor = executor(limits());
    executor.warmUp();
    ProcessHandle worker = ProcessHandle.of(executor.worker().pid().orElseThrow()).orElseThrow();

    executor.close();

    worker.onExit().get();
    assertThatThrownBy(() -> executor.run("SELECT 1"))
        .isInstanceOfSatisfying(
            QueryFailedException.class, e -> assertThat(e.kind()).isEqualTo(Kind.UNAVAILABLE));
  }

  /**
   * The image requires the app to be non-dumpable (its /proc closed to its own user), which
   * protects the key from the worker, which runs as the app's user. A dumpable app, like this test
   * JVM, starts no worker at all.
   */
  @Test
  void startsNoWorkerWhenTheAppMustBeNonDumpableButIsNot() {
    assumeThat(ProcessCredentials.selfNonDumpable()).isFalse();
    QueryProperties.Worker defaults = QueryTestSupport.worker();
    SafeQueryExecutor executor =
        executor(
            QueryTestSupport.limits(
                new QueryProperties.Worker(
                    defaults.memoryLimit(),
                    defaults.heap(),
                    defaults.startTimeout(),
                    defaults.killGrace(),
                    false,
                    true,
                    null,
                    List.of())));

    assertThatThrownBy(() -> executor.run("SELECT 1"))
        .isInstanceOfSatisfying(
            QueryFailedException.class, e -> assertThat(e.kind()).isEqualTo(Kind.UNAVAILABLE));
    assertThat(executor.worker().starts()).isZero();
    assertThat(executor.worker().pid()).isEmpty();
  }

  /**
   * The image starts the worker through its seccomp launcher (cblolz-sandbox). A launcher that runs
   * the worker without the filter (here a stand-in that only skips its "--") is caught: the worker
   * reports no filter and is refused, so no SQL runs outside the sandbox.
   */
  @Test
  void refusesAWorkerThatShouldBeSandboxedButIsNot(@TempDir Path dir) throws IOException {
    assumeThat(ProcessCredentials.self().seccompFilter())
        .as("this JVM must not be under a seccomp filter already")
        .isFalse();
    Path sandbox = dir.resolve("cblolz-sandbox");
    Files.writeString(sandbox, "#!/bin/sh\nshift\nexec \"$@\"\n");
    assertThat(sandbox.toFile().setExecutable(true)).isTrue();
    QueryProperties.Worker defaults = QueryTestSupport.worker();
    QueryProperties limits =
        QueryTestSupport.limits(
            new QueryProperties.Worker(
                defaults.memoryLimit(),
                defaults.heap(),
                defaults.startTimeout(),
                defaults.killGrace(),
                false,
                false,
                sandbox,
                List.of()));

    List<String> command = WorkerCommand.of(limits, System.getProperty("java.class.path"));
    int launcher = command.indexOf(sandbox.toString());
    assertThat(launcher).isPositive();
    assertThat(command.get(launcher + 1)).isEqualTo("--");
    assertThat(command.get(launcher + 2)).endsWith("/bin/java");

    SafeQueryExecutor executor = executor(limits);
    assertThatThrownBy(() -> executor.run("SELECT 1"))
        .isInstanceOfSatisfying(
            QueryFailedException.class, e -> assertThat(e.kind()).isEqualTo(Kind.UNAVAILABLE));
    assertThat(executor.worker().starts()).isZero();
  }

  /**
   * The image gives the worker extra JVM options (its class data archive, DuckDB's native library).
   * Whatever they make the JVM print, stdout stays the protocol: here a missing archive and class
   * loading logs, both written to stdout by default, would break the worker's first line.
   */
  @Test
  void extraJvmOptionsCannotWriteOnTheProtocol(@TempDir Path dir) {
    QueryProperties.Worker defaults = QueryTestSupport.worker();
    List<String> options =
        List.of(
            "-XX:SharedArchiveFile=" + dir.resolve("missing.jsa"),
            "-Xlog:cds=info",
            "-Xlog:class+load=info");
    QueryProperties limits =
        QueryTestSupport.limits(
            new QueryProperties.Worker(
                defaults.memoryLimit(),
                defaults.heap(),
                defaults.startTimeout(),
                defaults.killGrace(),
                false,
                false,
                null,
                options));

    List<String> command = WorkerCommand.of(limits, System.getProperty("java.class.path"));
    int classpath = command.indexOf("-cp");
    assertThat(command.indexOf(options.getFirst())).isPositive().isLessThan(classpath);
    assertThat(command.indexOf("-Xlog:disable"))
        .isGreaterThan(command.indexOf(options.getLast()))
        .isLessThan(classpath);

    SafeQueryExecutor executor = executor(limits);
    assertThat(executor.run("SELECT 1 AS n").rows()).hasSize(1);
  }

  /**
   * RT-018: the JVM writes the header of a fatal error ("# A fatal error has been detected...") to
   * stdout whatever its options say. The launcher moves the protocol to descriptor 3 and stdout to
   * stderr, so such output never reaches the protocol: here a stand-in writes it to stdout just
   * before the JVM starts.
   */
  @Test
  void whatTheWorkerWritesOnStdoutDoesNotReachTheProtocol() {
    QueryProperties limits = limits();
    List<String> command =
        new ArrayList<>(WorkerCommand.of(limits, System.getProperty("java.class.path")));
    int java = command.indexOf(Path.of(System.getProperty("java.home"), "bin", "java").toString());
    command.addAll(
        java,
        List.of(
            "/bin/sh",
            "-c",
            "echo '# A fatal error has been detected by the Java Runtime Environment:'; exec \"$@\"",
            "stdout-noise"));
    SafeQueryExecutor executor =
        new SafeQueryExecutor(limits, new WorkerProcess(limits, command, Duration.ofSeconds(10)));
    started.add(executor);

    assertThat(executor.run("SELECT 1 AS n").rows()).hasSize(1);
  }

  /** java -jar cblolz.jar: the worker's classes are nested in Boot's jar. */
  @Test
  void startsFromThePackagedJar() throws IOException {
    Optional<Path> jar;
    try (Stream<Path> files = Files.list(Path.of("target"))) {
      jar =
          files
              .filter(f -> f.getFileName().toString().matches("cblolz-.*\\.jar"))
              .filter(f -> !f.getFileName().toString().endsWith("-plain.jar"))
              .findFirst();
    }
    assumeThat(jar).as("run after mvn package").isPresent();
    QueryProperties limits = limits();
    SafeQueryExecutor executor =
        new SafeQueryExecutor(
            limits,
            new WorkerProcess(
                limits, WorkerCommand.of(limits, jar.get().toString()), Duration.ofSeconds(10)));
    started.add(executor);

    assertThat(WorkerCommand.of(limits, jar.get().toString()))
        .contains("-Dloader.main=" + QueryWorker.class.getName());
    assertThat(executor.run("SELECT count(*) AS n FROM teams").rows()).hasSize(1);
  }
}
