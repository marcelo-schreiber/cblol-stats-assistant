package com.cblolz.query;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;
import org.springframework.util.unit.DataSize;

/**
 * Limits for running generated SQL. Set in application.yml under {@code query}. Every limit is
 * enforced in code, by DuckDB or by the operating system, never by the prompt.
 *
 * @param database the cblolz.duckdb file, opened read-only
 * @param maxRows rows returned at most (the query is wrapped in a LIMIT)
 * @param maxCellChars characters per text cell, cut inside DuckDB before reaching the JVM
 * @param maxListElements elements per list cell
 * @param maxResponseBytes approximate size of all returned values together
 * @param timeout statement timeout inside the worker; the app kills the worker at {@code timeout +
 *     worker.killGrace}
 * @param memoryLimit DuckDB memory_limit, e.g. "128MB"
 * @param threads DuckDB threads
 * @param maxSqlLength characters of SQL accepted for validation
 * @param maxDepth nesting depth of DuckDB's parse tree (JSON levels) accepted
 * @param maxConcurrent queries running at the same time; the rest wait {@code busyWait}
 * @param busyWait how long a query waits for a free slot before giving up
 * @param worker the separate process that runs the queries
 */
@ConfigurationProperties(prefix = "query")
public record QueryProperties(
    Path database,
    int maxRows,
    int maxCellChars,
    int maxListElements,
    int maxResponseBytes,
    Duration timeout,
    String memoryLimit,
    int threads,
    int maxSqlLength,
    int maxDepth,
    int maxConcurrent,
    Duration busyWait,
    Worker worker) {

  /** DuckDB refuses to rebuild SQL from a parse tree deeper than 256; the wrapper adds levels. */
  static final int MAX_DEPTH_CEILING = 200;

  public QueryProperties {
    Objects.requireNonNull(database, "query.database");
    Objects.requireNonNull(timeout, "query.timeout");
    Objects.requireNonNull(memoryLimit, "query.memory-limit");
    Objects.requireNonNull(busyWait, "query.busy-wait");
    Objects.requireNonNull(worker, "query.worker");
    if (maxRows < 1
        || maxCellChars < 1
        || maxListElements < 1
        || maxResponseBytes < 1
        || threads < 1
        || maxSqlLength < 1
        || maxConcurrent < 1) {
      throw new IllegalArgumentException("query.* limits must be positive");
    }
    if (maxDepth < 8 || maxDepth > MAX_DEPTH_CEILING) {
      throw new IllegalArgumentException(
          "query.max-depth must be between 8 and " + MAX_DEPTH_CEILING + ": " + maxDepth);
    }
    if (!memoryLimit.matches("\\d+\\s*[KMG]i?B")) {
      throw new IllegalArgumentException("query.memory-limit must look like 128MB: " + memoryLimit);
    }
  }

  /**
   * The worker: a separate JVM that opens DuckDB and runs every query. The operating system caps
   * its memory, so a query that escapes DuckDB's memory_limit kills only the worker, which is
   * started again.
   *
   * @param memoryLimit RLIMIT_DATA of the worker (writable memory: JVM heap, DuckDB, thread stacks)
   * @param heap the worker's maximum Java heap (-Xmx)
   * @param startTimeout how long to wait for a new worker to open the database
   * @param killGrace extra time after {@code timeout} before the app kills the worker: DuckDB
   *     cannot interrupt the planning of a query, only its execution
   * @param eagerStart start the worker when the app starts, so the first question does not wait
   * @param requireNonDumpableApp start no worker unless the app's process is non-dumpable: then no
   *     other process of its user (the worker runs as the app's user, and could run native code
   *     after a DuckDB bug) can open its {@code /proc} entries (environment, memory). The image
   *     makes the app non-dumpable by making the java binary execute-only, and sets this
   * @param sandbox launcher that puts the worker under a seccomp filter before running it (no
   *     network, no new processes, no signals to other processes, no ptrace, none of the kernel
   *     interfaces used to escape a container), or null for none (local runs and tests). The image
   *     sets it to its cblolz-sandbox; then a worker that reports no filter is refused
   * @param jvmOptions extra options for the worker's JVM, before its class path (the image sets its
   *     class data archive and the directory of DuckDB's native library). Each starts with {@code
   *     -}; JVM logging stays on stderr whatever they say, because stdout is the protocol
   */
  public record Worker(
      DataSize memoryLimit,
      DataSize heap,
      Duration startTimeout,
      Duration killGrace,
      boolean eagerStart,
      boolean requireNonDumpableApp,
      Path sandbox,
      List<String> jvmOptions) {

    /** A worker for a dumpable app (local runs and tests). */
    public Worker(
        DataSize memoryLimit,
        DataSize heap,
        Duration startTimeout,
        Duration killGrace,
        boolean eagerStart) {
      this(memoryLimit, heap, startTimeout, killGrace, eagerStart, false, null, List.of());
    }

    @ConstructorBinding
    public Worker {
      sandbox = sandbox == null || sandbox.toString().isBlank() ? null : sandbox;
      jvmOptions = jvmOptions == null ? List.of() : List.copyOf(jvmOptions);
      for (String option : jvmOptions) {
        if (option.length() < 2 || !option.startsWith("-") || !option.equals(option.strip())) {
          throw new IllegalArgumentException(
              "query.worker.jvm-options must be JVM options starting with -: " + option);
        }
      }
      if (sandbox != null && !sandbox.isAbsolute()) {
        throw new IllegalArgumentException(
            "query.worker.sandbox must be an absolute path: " + sandbox);
      }
      Objects.requireNonNull(memoryLimit, "query.worker.memory-limit");
      Objects.requireNonNull(heap, "query.worker.heap");
      Objects.requireNonNull(startTimeout, "query.worker.start-timeout");
      Objects.requireNonNull(killGrace, "query.worker.kill-grace");
      if (memoryLimit.toMegabytes() < 128) {
        throw new IllegalArgumentException(
            "query.worker.memory-limit below 128MB cannot open DuckDB: " + memoryLimit);
      }
      if (heap.toMegabytes() < 16 || heap.compareTo(memoryLimit) >= 0) {
        throw new IllegalArgumentException(
            "query.worker.heap must be at least 16MB and below the memory limit: " + heap);
      }
      if (startTimeout.isNegative() || startTimeout.isZero() || killGrace.isNegative()) {
        throw new IllegalArgumentException("query.worker durations must be positive");
      }
    }
  }
}
