package com.cblolz.query;

import com.cblolz.query.QueryFailedException.Kind;
import com.cblolz.query.WorkerProtocol.Config;
import com.cblolz.query.WorkerProtocol.Ready;
import com.cblolz.query.WorkerProtocol.Request;
import com.cblolz.query.WorkerProtocol.Response;
import java.io.BufferedInputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The app's side of the worker process ({@link QueryWorker}): starts it with an operating-system
 * memory cap (RLIMIT_DATA, through {@code ulimit} in {@code /bin/sh}) and an empty environment, as
 * the app's own user (hosts such as Render take away the capabilities to switch user, and the image
 * behaves the same everywhere: the app is non-dumpable instead); sends requests, matches responses,
 * and kills it when a query passes {@code timeout + kill-grace} (DuckDB cannot interrupt the
 * planning of a query) or runs out of memory (near the cap the worker may not survive the next
 * query). When the worker dies, every query it was running fails and a new worker starts.
 */
final class WorkerProcess implements AutoCloseable {

  private static final Logger log = LoggerFactory.getLogger(WorkerProcess.class);

  /** After a failed start, queries fail fast for this long instead of starting a JVM each. */
  private static final Duration START_RETRY = Duration.ofSeconds(10);

  private static QueryFailedException killedByOther() {
    return new QueryFailedException(
        Kind.BUSY, QueryProblem.of(QueryProblem.Code.KILLED_BY_OTHER), null);
  }

  private final QueryProperties properties;
  private final List<String> command;
  private final Duration hardTimeout;
  private final int maxResponseLine;
  private final ReentrantLock startLock = new ReentrantLock();
  private final AtomicLong ids = new AtomicLong();
  private final AtomicInteger starts = new AtomicInteger();
  private volatile Running current;
  private volatile long failedStartAt;
  private volatile boolean closed;
  private volatile long lastPeakRssKb = -1;

  WorkerProcess(QueryProperties properties) {
    this(
        properties,
        WorkerCommand.of(properties, System.getProperty("java.class.path")),
        properties.timeout().plus(properties.worker().killGrace()));
  }

  /**
   * @param hardTimeout how long a query may take before the worker is killed
   */
  WorkerProcess(QueryProperties properties, List<String> command, Duration hardTimeout) {
    this.properties = properties;
    this.command = List.copyOf(command);
    this.hardTimeout = hardTimeout;
    // JSON escaping can make a cut text up to 6x longer; the schema rides on the ready line.
    this.maxResponseLine = properties.maxResponseBytes() * 8 + (1 << 20);
  }

  /** Runs one query in the worker, starting one first if needed. */
  QueryResult query(String sql) {
    Running worker = running();
    long id = ids.incrementAndGet();
    CompletableFuture<Response> response = new CompletableFuture<>();
    worker.pending.put(id, response);
    try {
      if (worker.dead) {
        throw killedByOther();
      }
      try {
        worker.send(WorkerProtocol.write(new Request(id, sql)));
      } catch (IOException e) {
        // The worker is dying; the reader fails this query when its output ends.
        log.debug("Cannot write to query worker: {}", e.getMessage());
      }
      Response answer = response.get(hardTimeout.toNanos(), TimeUnit.NANOSECONDS);
      if (answer.error() != null) {
        if (answer.error().kind() == Kind.MEMORY) {
          // malloc failed at the cap: the worker answered, but it may not survive the next query.
          worker.kill(id, "ran out of memory");
        } else if (answer.error().kind() == Kind.UNAVAILABLE) {
          // Its database is broken (a fatal DuckDB error invalidates the instance) or could not be
          // opened: a new worker opens it from scratch, as after a restart.
          worker.kill(id, "lost its database");
        }
        throw answer.error().toException();
      }
      return answer.result();
    } catch (TimeoutException e) {
      log.warn(
          "Query {} passed {} ms; killing query worker {} | sql: {}",
          id,
          hardTimeout.toMillis(),
          worker.pid,
          QueryEngine.abbreviate(sql));
      worker.kill(id, "passed its deadline");
      throw new QueryFailedException(Kind.TIMEOUT, QueryEngine.timeout(properties.timeout()), null);
    } catch (ExecutionException e) {
      if (e.getCause() instanceof QueryException failure) {
        throw failure;
      }
      throw new IllegalStateException("Query worker failed", e.getCause());
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new QueryFailedException(Kind.BUSY, QueryProblem.of(QueryProblem.Code.INTERRUPTED), e);
    } finally {
      worker.pending.remove(id);
    }
  }

  DatabaseSchema schema() {
    return running().schema;
  }

  /** Starts the worker now, so the first question does not wait for it. Never throws. */
  void warmUp() {
    try {
      running();
    } catch (QueryException e) {
      // Already logged.
    }
  }

  /**
   * Whether a question would find a worker now. Reading it starts nothing: a worker that died is
   * already being replaced in the background, and one that failed to start is tried again only by
   * the next query (at most once every {@link #START_RETRY}).
   */
  SafeQueryExecutor.WorkerState state() {
    if (closed) {
      return SafeQueryExecutor.WorkerState.UNAVAILABLE;
    }
    Running worker = current;
    if (worker != null && !worker.dead) {
      return SafeQueryExecutor.WorkerState.READY;
    }
    if (startLock.isLocked()) {
      return SafeQueryExecutor.WorkerState.STARTING;
    }
    // Not running and nobody starting one: either the last start failed (it stays down until a
    // query tries again), or the warm-up or the restart after a death has not taken the lock yet.
    return failedStartAt != 0
        ? SafeQueryExecutor.WorkerState.UNAVAILABLE
        : SafeQueryExecutor.WorkerState.STARTING;
  }

  /** Workers started so far (each restart counts). */
  int starts() {
    return starts.get();
  }

  OptionalLong pid() {
    Running worker = current;
    return worker == null || worker.dead ? OptionalLong.empty() : OptionalLong.of(worker.pid);
  }

  /** The worker's peak resident memory at its last response, in kB (-1 before any). */
  long lastPeakRssKb() {
    return lastPeakRssKb;
  }

  @Override
  public void close() {
    closed = true;
    Running worker = current;
    if (worker != null) {
      worker.stop();
    }
  }

  private Running running() {
    Running worker = current;
    if (worker != null && !worker.dead) {
      return worker;
    }
    startLock.lock();
    try {
      worker = current;
      if (worker != null && !worker.dead) {
        return worker;
      }
      if (closed) {
        throw unavailable();
      }
      if (failedStartAt != 0 && System.nanoTime() - failedStartAt < START_RETRY.toNanos()) {
        throw unavailable();
      }
      worker = start();
      current = worker;
      failedStartAt = 0;
      if (closed) {
        // close() ran while this worker was starting.
        worker.stop();
        throw unavailable();
      }
      return worker;
    } finally {
      startLock.unlock();
    }
  }

  private Running start() {
    if (properties.worker().requireNonDumpableApp() && !ProcessCredentials.selfNonDumpable()) {
      // Fail closed: a worker could read this process's environment (the API key) and memory.
      failedStartAt = System.nanoTime();
      log.error(
          "Query worker not started: the app is dumpable, so a worker could read its environment"
              + " and memory (is the java binary execute-only, mode 0711?)");
      throw unavailable();
    }
    long begin = System.nanoTime();
    ProcessBuilder builder =
        new ProcessBuilder(command).directory(new File(System.getProperty("java.io.tmpdir")));
    // Nothing of the app's environment (API keys included) reaches the process that runs SQL.
    builder.environment().clear();
    builder.environment().put("MALLOC_ARENA_MAX", "2");
    Running worker;
    try {
      worker = new Running(builder.start());
      worker.send(WorkerProtocol.write(Config.of(properties)));
    } catch (IOException e) {
      failedStartAt = System.nanoTime();
      log.error("Cannot start the query worker: {}", e.getMessage());
      throw unavailable();
    }
    try {
      Ready ready =
          worker.ready.get(properties.worker().startTimeout().toNanos(), TimeUnit.NANOSECONDS);
      if (!ready.ready()) {
        throw new IllegalStateException(
            WorkerProtocol.oneLine(
                String.valueOf(ready.detail()), WorkerProtocol.MAX_DETAIL_CHARS));
      }
      ProcessCredentials credentials =
          ready.credentials() == null ? ProcessCredentials.UNKNOWN : ready.credentials();
      if (properties.worker().sandbox() != null
          && !(credentials.seccompFilter() && credentials.noNewPrivs())) {
        // Fail closed: the sandbox is configured but the worker runs without its filter.
        throw new IllegalStateException(
            "it should run under the sandbox's seccomp filter but reports " + credentials);
      }
      worker.schema = ready.schema();
      worker.started = true;
      starts.incrementAndGet();
      if (ready.dataLimitBytes() < 0) {
        log.warn("Query worker {} runs WITHOUT an operating-system memory limit", worker.pid);
      }
      log.info(
          "Query worker {} ready in {} ms (memory limit {} MB, uid {}, seccomp {}, cds {})",
          worker.pid,
          Duration.ofNanos(System.nanoTime() - begin).toMillis(),
          ready.dataLimitBytes() >> 20,
          credentials.uid(),
          credentials.seccompFilter(),
          WorkerProtocol.oneLine(String.valueOf(ready.classData()), 256));
      return worker;
    } catch (TimeoutException | ExecutionException | RuntimeException e) {
      failedStartAt = System.nanoTime();
      log.error(
          "Query worker did not start: {}",
          e instanceof TimeoutException
              ? "not ready after " + properties.worker().startTimeout()
              : e.getMessage());
      worker.kill(null, "did not start");
      throw unavailable();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      worker.kill(null, "did not start");
      throw unavailable();
    }
  }

  private static QueryFailedException unavailable() {
    return QueryEngine.unavailable(null);
  }

  private void restartAfter(Running dead) {
    if (!closed && dead.started && current == dead) {
      Thread.ofVirtual().name("query-worker-restart").start(this::warmUp);
    }
  }

  /** One worker process and the queries waiting for its answers. */
  private final class Running {

    final Process process;
    final long pid;
    final OutputStream stdin;
    final Map<Long, CompletableFuture<Response>> pending = new ConcurrentHashMap<>();
    final CompletableFuture<Ready> ready = new CompletableFuture<>();
    volatile DatabaseSchema schema;
    volatile boolean started;
    volatile boolean dead;
    volatile boolean stopping;
    volatile Long killedFor;
    volatile String killReason;

    Running(Process process) {
      this.process = process;
      this.pid = process.pid();
      this.stdin = process.getOutputStream();
      Thread.ofPlatform().daemon().name("query-worker-" + pid).start(this::readAnswers);
      Thread.ofPlatform().daemon().name("query-worker-log-" + pid).start(this::forwardLogs);
    }

    void send(String line) throws IOException {
      synchronized (stdin) {
        stdin.write((line + "\n").getBytes(StandardCharsets.UTF_8));
        stdin.flush();
      }
    }

    /**
     * Kills the process; {@code forQuery} is the query that caused it (deadline or memory), whose
     * neighbours are told to try again.
     */
    void kill(Long forQuery, String reason) {
      killedFor = forQuery;
      killReason = reason;
      // Dead from now on: no new query goes to it while the reader sees the end of its output.
      dead = true;
      process.destroyForcibly();
    }

    /** Asks the worker to exit (end of its stdin), then kills it if it does not. */
    void stop() {
      stopping = true;
      try {
        stdin.close();
        if (!process.waitFor(2, TimeUnit.SECONDS)) {
          process.destroyForcibly();
        }
      } catch (IOException e) {
        process.destroyForcibly();
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        process.destroyForcibly();
      }
    }

    private void readAnswers() {
      try (InputStream out = new BufferedInputStream(process.getInputStream())) {
        String line;
        while ((line = WorkerProtocol.readLine(out, maxResponseLine)) != null) {
          if (!ready.isDone()) {
            ready.complete(WorkerProtocol.read(line, Ready.class));
            continue;
          }
          Response response = WorkerProtocol.read(line, Response.class);
          lastPeakRssKb = response.peakRssKb();
          CompletableFuture<Response> waiting = pending.remove(response.id());
          if (waiting != null) {
            waiting.complete(response);
          }
        }
      } catch (IOException e) {
        if (!stopping && killedFor == null) {
          log.error("Query worker {} broke the protocol: {}", pid, e.getMessage());
        }
        process.destroyForcibly();
      } finally {
        died();
      }
    }

    private void died() {
      dead = true;
      ready.complete(
          new Ready(false, pid, -1, null, null, "The worker exited before it was ready", null));
      int exit = exitCode();
      Long killer = killedFor;
      if (!stopping) {
        if (killer != null) {
          log.warn("Query worker {} killed: query {} {}", pid, killer, killReason);
        } else if (started) {
          log.warn(
              "Query worker {} died (exit {}) with {} queries running; probably out of memory",
              pid,
              exit,
              pending.size());
        }
      }
      pending.forEach((id, waiting) ->
          waiting.completeExceptionally(
              killer != null
                  ? killedByOther()
                  : new QueryFailedException(
                      Kind.MEMORY, QueryProblem.of(QueryProblem.Code.WORKER_DIED), null)));
      pending.clear();
      restartAfter(this);
    }

    private int exitCode() {
      try {
        return process.waitFor(2, TimeUnit.SECONDS) ? process.exitValue() : -1;
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        return -1;
      }
    }

    /**
     * Logs what the worker writes to stderr, its logs and anything its JVM prints. Its text is not
     * trusted (native code in the worker after a DuckDB bug writes what it wants): lines capped, a
     * budget per minute, one log line each with the worker's pid (RT-016, RT-017).
     */
    private void forwardLogs() {
      WorkerLogs.forward(process.getErrorStream(), pid);
    }
  }
}
