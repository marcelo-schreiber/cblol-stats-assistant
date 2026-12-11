package com.cblolz.query;

import com.cblolz.query.WorkerProtocol.Config;
import com.cblolz.query.WorkerProtocol.Failure;
import com.cblolz.query.WorkerProtocol.Ready;
import com.cblolz.query.WorkerProtocol.Request;
import com.cblolz.query.WorkerProtocol.Response;
import java.io.BufferedInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The worker process: opens the database and runs queries for the app ({@link SafeQueryExecutor}).
 * Started by the app with an operating-system memory cap (RLIMIT_DATA) and an empty environment;
 * reads the config and then requests from stdin, writes the ready line and then responses to file
 * descriptor 3 ({@link #PROTOCOL_FD}), logs to stderr. Exits when stdin closes (the app stopped or
 * replaced it).
 */
public final class QueryWorker {

  private static final Logger log = LoggerFactory.getLogger(QueryWorker.class);

  /** Stack of the threads that run queries: DuckDB's parser and planner recurse on it. */
  private static final long QUERY_STACK_BYTES = 8L << 20;

  private static final long PARENT_POLL_MILLIS = 250;

  /** Prefix of the temp file DuckDB's driver extracts its native library to. */
  static final String DUCKDB_LIBRARY = "libduckdb_java";

  /**
   * Where the protocol goes: the app's pipe, which the launcher moves from stdout to this
   * descriptor and replaces stdout with stderr ({@code exec "$@" 3>&1 1>&2}, see {@link
   * WorkerProcess#command}). So nothing the JVM writes on its own, such as the header of a fatal
   * error, which no option keeps off stdout (RT-018), can reach the protocol.
   */
  static final Path PROTOCOL_FD = Path.of("/proc/self/fd/3");

  private QueryWorker() {}

  public static void main(String[] args) {
    OutputStream protocol;
    try {
      protocol = new FileOutputStream(PROTOCOL_FD.toFile());
    } catch (IOException e) {
      System.err.println("No protocol descriptor (3): start the worker through WorkerProcess");
      System.exit(2);
      return;
    }
    // Anything printed (logs included) goes to stderr.
    System.setOut(System.err);
    exitWithParent();
    System.exit(run(System.in, protocol));
  }

  /**
   * Stops this process at once if its parent (the app) goes away, so a worker never outlives it,
   * even in the middle of a query.
   */
  private static void exitWithParent() {
    long parent = parentPid();
    Runnable watch =
        () -> {
          while (parentPid() == parent && parent > 1) {
            try {
              Thread.sleep(PARENT_POLL_MILLIS);
            } catch (InterruptedException e) {
              return;
            }
          }
          // No shutdown hooks: nothing here needs to be saved.
          Runtime.getRuntime().halt(3);
        };
    Thread thread = new Thread(null, watch, "parent-watch", 256 * 1024);
    thread.setDaemon(true);
    thread.start();
  }

  private static long parentPid() {
    return ProcessHandle.current().parent().map(ProcessHandle::pid).orElse(-1L);
  }

  /**
   * @return the exit code: 0 when stdin closed, 1 when the database could not be opened, 2 on a
   *     protocol error
   */
  static int run(InputStream stdin, OutputStream stdout) {
    InputStream in = new BufferedInputStream(stdin);
    Output out = new Output(stdout);
    Config config;
    try {
      String first = WorkerProtocol.readLine(in, 64 * 1024);
      if (first == null) {
        return 2;
      }
      config = WorkerProtocol.read(first, Config.class);
    } catch (IOException e) {
      log.error("Bad worker config: {}", e.getMessage());
      return 2;
    }
    QueryProperties limits = config.toProperties();
    long pid = ProcessHandle.current().pid();
    try (ReadOnlyDatabase database = new ReadOnlyDatabase(limits)) {
      QueryEngine engine =
          new QueryEngine(
              database, new SqlValidator(limits.maxSqlLength(), limits.maxDepth()), limits);
      DatabaseSchema schema;
      try {
        schema = engine.schema();
      } catch (QueryFailedException e) {
        out.send(
            new Ready(
                false,
                pid,
                dataLimitBytes(),
                ProcessCredentials.self(),
                null,
                e.getMessage(),
                null));
        return 1;
      }
      deleteExtractedLibrary();
      ProcessCredentials credentials = ProcessCredentials.self();
      out.send(
          new Ready(
              true,
              pid,
              dataLimitBytes(),
              credentials,
              schema,
              null,
              ProcessEnvironment.classDataArchives()));
      log.info(
          "Query worker {} ready (data limit {} bytes, uid {})",
          pid,
          dataLimitBytes(),
          credentials.uid());
      return serve(in, out, engine, limits);
    } catch (Exception e) {
      log.error(
          "Query worker failed: {}",
          WorkerProtocol.oneLine(e.toString(), QueryEngine.MAX_LOG_DETAIL_CHARS));
      return 2;
    }
  }

  private static int serve(InputStream in, Output out, QueryEngine engine, QueryProperties limits)
      throws IOException {
    // A request is at most max-sql-length characters (4 bytes each in UTF-8) plus its envelope.
    int maxLine = limits.maxSqlLength() * 4 + 4096;
    ExecutorService pool = Executors.newFixedThreadPool(limits.maxConcurrent(), queryThreads());
    try {
      String line;
      while ((line = WorkerProtocol.readLine(in, maxLine)) != null) {
        Request request = WorkerProtocol.read(line, Request.class);
        pool.execute(() -> out.send(answer(engine, request)));
      }
      // stdin closed: let running queries answer (each stops at its timeout), then exit.
      pool.shutdown();
      pool.awaitTermination(limits.timeout().toMillis() + 1000, TimeUnit.MILLISECONDS);
      return 0;
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return 0;
    } finally {
      pool.shutdownNow();
    }
  }

  private static Response answer(QueryEngine engine, Request request) {
    try {
      return new Response(request.id(), engine.run(request.sql()), null, peakRssKb());
    } catch (QueryException e) {
      return new Response(request.id(), null, Failure.of(e), peakRssKb());
    } catch (RuntimeException e) {
      log.error("Unexpected error running a query", e);
      return new Response(
          request.id(),
          null,
          Failure.of(
              new QueryFailedException(
                  QueryFailedException.Kind.ERROR, QueryProblem.of(QueryProblem.Code.INTERNAL), e)),
          peakRssKb());
    }
  }

  private static ThreadFactory queryThreads() {
    AtomicInteger count = new AtomicInteger();
    return task -> {
      Thread thread = new Thread(null, task, "query-" + count.incrementAndGet(), QUERY_STACK_BYTES);
      thread.setDaemon(true);
      return thread;
    };
  }

  /**
   * Deletes the copy of DuckDB's native library (~70 MB) that its driver extracted to the temp
   * directory to load it. The driver deletes it only at a normal exit, and the app kills workers
   * (deadline, memory): without this, every killed worker would leave one on disk. The library
   * stays mapped after the file is gone.
   */
  static void deleteExtractedLibrary() {
    Path tmp = Path.of(System.getProperty("java.io.tmpdir")).toAbsolutePath();
    try (var maps = Files.lines(Path.of("/proc/self/maps"))) {
      maps.map(line -> line.indexOf('/') < 0 ? null : line.substring(line.indexOf('/')))
          .filter(path -> path != null && path.endsWith(".so"))
          .map(Path::of)
          .filter(path -> path.getFileName().toString().startsWith(DUCKDB_LIBRARY))
          .filter(path -> tmp.equals(path.getParent()))
          .distinct()
          .forEach(QueryWorker::delete);
    } catch (IOException | RuntimeException e) {
      // Not Linux: the driver's own deleteOnExit is all there is.
      log.debug("Cannot look for DuckDB's extracted library: {}", e.toString());
    }
  }

  private static void delete(Path library) {
    try {
      Files.deleteIfExists(library);
    } catch (IOException e) {
      log.warn("Cannot delete DuckDB's extracted library: {}", e.toString());
    }
  }

  /** The RLIMIT_DATA this process runs under, or -1 if unlimited or unknown (not Linux). */
  static long dataLimitBytes() {
    return procValue(Path.of("/proc/self/limits"), "Max data size");
  }

  /** VmHWM: the most resident memory this process reached (JVM + DuckDB), or -1. */
  static long peakRssKb() {
    return procValue(Path.of("/proc/self/status"), "VmHWM:");
  }

  /** The first number after {@code prefix} in a /proc file (the soft limit, or the kB value). */
  private static long procValue(Path file, String prefix) {
    try {
      for (String line : Files.readAllLines(file)) {
        if (line.startsWith(prefix)) {
          String value = line.substring(prefix.length()).trim().split("\\s+")[0];
          return value.chars().allMatch(Character::isDigit) ? Long.parseLong(value) : -1;
        }
      }
    } catch (IOException | RuntimeException e) {
      // Not Linux: no limit to report.
    }
    return -1;
  }

  /** Whole lines to stdout, one writer at a time. */
  private static final class Output {

    private final OutputStream stream;

    Output(OutputStream stream) {
      this.stream = stream;
    }

    synchronized void send(Object message) {
      try {
        stream.write((WorkerProtocol.write(message) + "\n").getBytes(StandardCharsets.UTF_8));
        stream.flush();
      } catch (IOException e) {
        // The app is gone; stdin will close too.
        log.warn("Cannot write to the app: {}", e.getMessage());
      }
    }
  }
}
