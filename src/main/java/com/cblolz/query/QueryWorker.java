package com.cblolz.query;

import com.cblolz.query.WorkerProtocol.Config;
import com.cblolz.query.WorkerProtocol.Failure;
import com.cblolz.query.WorkerProtocol.Ready;
import com.cblolz.query.WorkerProtocol.Request;
import com.cblolz.query.WorkerProtocol.Response;
import java.io.BufferedInputStream;
import java.io.FileDescriptor;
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
 * reads the config and then requests from stdin, writes the ready line and then responses to
 * stdout, logs to stderr. Exits when stdin closes (the app stopped or replaced it).
 */
public final class QueryWorker {

  private static final Logger log = LoggerFactory.getLogger(QueryWorker.class);

  /** Stack of the threads that run queries: DuckDB's parser and planner recurse on it. */
  private static final long QUERY_STACK_BYTES = 8L << 20;

  private QueryWorker() {}

  public static void main(String[] args) {
    // stdout carries the protocol only: anything printed (logs included) goes to stderr.
    OutputStream protocol = new FileOutputStream(FileDescriptor.out);
    System.setOut(System.err);
    System.exit(run(System.in, protocol));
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
        out.send(new Ready(false, pid, dataLimitBytes(), null, e.detailForModel()));
        return 1;
      }
      out.send(new Ready(true, pid, dataLimitBytes(), schema, null));
      log.info("Query worker {} ready (data limit {} bytes)", pid, dataLimitBytes());
      return serve(in, out, engine, limits);
    } catch (Exception e) {
      log.error("Query worker failed: {}", e.toString());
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
                  QueryFailedException.Kind.ERROR, "Erro interno ao consultar os dados.", e)),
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
