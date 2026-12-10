package com.cblolz.query;

import static com.cblolz.query.QueryTestSupport.limits;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assumptions.assumeThat;

import com.cblolz.TestDatabase;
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
                WorkerProcess.command(limits, System.getProperty("java.class.path")),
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
              assertThat(e.userMessage()).contains("memória");
              assertThat(e.detailForModel()).contains("memória").doesNotContain("SET", "MiB");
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
              assertThat(e.detailForModel()).contains("30 s");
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
    assertThat(e.detailForModel()).isEqualTo(WorkerProcess.DIED_DETAIL);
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
    assertThat(second.get().detailForModel()).isEqualTo(WorkerProcess.KILLED_BY_OTHER_DETAIL);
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
              assertThat(e.userMessage()).contains("ocupado");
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
            QueryRejectedException.class, e -> assertThat(e.detailForModel()).contains("getenv"));
    assertThatThrownBy(() -> executor.run("SELECT CAST('abc' AS INTEGER) AS n"))
        .isInstanceOfSatisfying(
            QueryFailedException.class,
            e -> {
              assertThat(e.kind()).isEqualTo(Kind.ERROR);
              assertThat(e.detailForModel()).contains("Conversion");
            });
    // Too long or empty: refused in the app, before reaching the worker.
    assertThatThrownBy(() -> executor.run(" ")).isInstanceOf(QueryRejectedException.class);
    assertThatThrownBy(() -> executor.run("SELECT '" + "x".repeat(10_001) + "'"))
        .hasMessageContaining("máximo");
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
              assertThat(e.detailForModel()).doesNotContain("does/not/exist");
            });
    long start = System.nanoTime();
    assertThatThrownBy(executor::schema).isInstanceOf(QueryFailedException.class);
    assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofMillis(200));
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
   * Stand-in for the image's privileged setpriv: drops what needs privileges (switching user,
   * raising capabilities), runs the real setpriv with the rest (no_new_privs, parent-death signal,
   * dropping capabilities) and writes down its pid, which the keeper and the worker keep.
   */
  private static final String FAKE_SETPRIV =
      """
      #!/bin/sh
      echo $$ >> "$(dirname "$0")/pids"
      for a in "$@"; do
        shift
        case $a in
          --reuid=*|--regid=*|--clear-groups|--inh-caps=+*|--ambient-caps=+*) ;;
          *) set -- "$@" "$a" ;;
        esac
      done
      exec /usr/bin/setpriv "$@"
      """;

  private static boolean running(long pid) {
    try {
      String stat = Files.readString(Path.of("/proc", String.valueOf(pid), "stat"));
      return stat.charAt(stat.lastIndexOf(')') + 2) != 'Z';
    } catch (IOException e) {
      return false;
    }
  }

  /**
   * The image runs the worker as its own user, under a keeper shell that the app can kill. If the
   * worker still runs as the app's user (here: setpriv could not switch), no SQL runs in it (fail
   * closed), and killing the keeper takes the worker with it.
   */
  @Test
  void refusesAWorkerThatShouldRunAsAnotherUserButDoesNot(@TempDir Path dir) throws Exception {
    assumeThat(Path.of("/usr/bin/setpriv")).isExecutable();
    Path setpriv = dir.resolve("setpriv");
    Files.writeString(setpriv, FAKE_SETPRIV);
    assertThat(setpriv.toFile().setExecutable(true)).isTrue();
    QueryProperties.Worker defaults = QueryTestSupport.worker();
    QueryProperties limits =
        QueryTestSupport.limits(
            new QueryProperties.Worker(
                defaults.memoryLimit(),
                defaults.heap(),
                defaults.startTimeout(),
                defaults.killGrace(),
                false,
                "cblolz-worker",
                setpriv,
                false));

    List<String> command = WorkerProcess.command(limits, System.getProperty("java.class.path"));
    assertThat(command.get(0)).isEqualTo(setpriv.toString());
    assertThat(command)
        .contains(
            "--ambient-caps=+kill,+setuid,+setgid",
            "--reuid=cblolz-worker",
            "--regid=cblolz-worker",
            "--inh-caps=-all",
            "--ambient-caps=-all",
            "--no-new-privs",
            "--pdeathsig=KILL");
    assertThat(command.subList(command.lastIndexOf("--") + 1, command.size()))
        .startsWith("/bin/sh", "-c")
        .contains(QueryWorker.class.getName());

    SafeQueryExecutor executor = executor(limits);
    assertThatThrownBy(() -> executor.run("SELECT 1"))
        .isInstanceOfSatisfying(
            QueryFailedException.class, e -> assertThat(e.kind()).isEqualTo(Kind.UNAVAILABLE));

    // The keeper (first pid) and the worker (second) both ran, and both are gone.
    List<Long> pids = Files.readAllLines(dir.resolve("pids")).stream().map(Long::valueOf).toList();
    assertThat(pids).hasSize(2);
    long deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
    while (pids.stream().anyMatch(SafeQueryExecutorIT::running) && System.nanoTime() < deadline) {
      Thread.sleep(50);
    }
    assertThat(pids).noneMatch(SafeQueryExecutorIT::running);
  }

  /**
   * The image requires the app to be non-dumpable (its /proc closed to its own user), which
   * protects the key when the worker shares the app's user (Render). A dumpable app, like this test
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
                    "none",
                    null,
                    true)));

    assertThatThrownBy(() -> executor.run("SELECT 1"))
        .isInstanceOfSatisfying(
            QueryFailedException.class, e -> assertThat(e.kind()).isEqualTo(Kind.UNAVAILABLE));
    assertThat(executor.worker().starts()).isZero();
    assertThat(executor.worker().pid()).isEmpty();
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
                limits,
                WorkerProcess.command(limits, jar.get().toString()),
                Duration.ofSeconds(10)));
    started.add(executor);

    assertThat(WorkerProcess.command(limits, jar.get().toString()))
        .contains("-Dloader.main=" + QueryWorker.class.getName());
    assertThat(executor.run("SELECT count(*) AS n FROM teams").rows()).hasSize(1);
  }
}
