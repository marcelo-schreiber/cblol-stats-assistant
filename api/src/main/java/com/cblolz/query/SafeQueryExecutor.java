package com.cblolz.query;

import com.cblolz.query.QueryFailedException.Kind;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Runs generated SQL safely, for the app. Waits for one of {@code max-concurrent} slots, then hands
 * the SQL to the worker process ({@link QueryWorker}), which validates, wraps and runs it ({@link
 * QueryEngine}) under an operating-system memory cap. DuckDB's memory_limit does not cover every
 * allocation, so a query that escapes it kills only the worker, which starts again; a query that
 * passes {@code timeout + worker.kill-grace} (planning included) gets the worker killed too.
 */
public final class SafeQueryExecutor implements SqlExecutor, AutoCloseable {

  private static final Logger log = LoggerFactory.getLogger(SafeQueryExecutor.class);

  private final QueryProperties limits;
  private final WorkerProcess worker;
  private final Semaphore slots;

  public SafeQueryExecutor(QueryProperties limits) {
    this(limits, new WorkerProcess(limits));
  }

  SafeQueryExecutor(QueryProperties limits, WorkerProcess worker) {
    this.limits = limits;
    this.worker = worker;
    this.slots = new Semaphore(limits.maxConcurrent(), true);
  }

  @Override
  public QueryResult run(String sql) {
    // Cheap checks here too, so a huge text never crosses to the worker.
    SqlValidator.checkLength(sql, limits.maxSqlLength());
    boolean acquired;
    try {
      acquired = slots.tryAcquire(limits.busyWait().toMillis(), TimeUnit.MILLISECONDS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new QueryFailedException(Kind.BUSY, QueryProblem.of(QueryProblem.Code.INTERRUPTED), e);
    }
    if (!acquired) {
      log.warn("No free query slot after {}", limits.busyWait());
      throw new QueryFailedException(Kind.BUSY, QueryProblem.of(QueryProblem.Code.NO_SLOT), null);
    }
    try {
      return worker.query(sql);
    } finally {
      slots.release();
    }
  }

  @Override
  public int maxRows() {
    return limits.maxRows();
  }

  @Override
  public DatabaseSchema schema() {
    return worker.schema();
  }

  /** Starts the worker process now, so the first question does not wait for it. Never throws. */
  public void warmUp() {
    worker.warmUp();
  }

  /** The worker's state, for {@code GET /api/status}. Cheap, and starts nothing. */
  public WorkerState workerState() {
    return worker.state();
  }

  /** Whether a question would find the worker that runs its SQL. */
  public enum WorkerState {
    /** Running: questions are answered now. */
    READY,
    /** Being started (the app just started, or the last one died and is being replaced). */
    STARTING,
    /** Did not start (it is tried again on the next question), or the app is stopping. */
    UNAVAILABLE
  }

  WorkerProcess worker() {
    return worker;
  }

  /** Stops the worker process. */
  @Override
  public void close() {
    worker.close();
  }
}
