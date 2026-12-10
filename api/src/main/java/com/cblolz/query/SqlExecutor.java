package com.cblolz.query;

/**
 * Runs generated SQL and describes what it may read. In the app this is {@link SafeQueryExecutor}
 * (a separate process with an operating-system memory cap); {@link QueryEngine} runs in the current
 * process and is meant for the worker itself and for tests.
 */
public interface SqlExecutor {

  /**
   * @throws QueryRejectedException if the SQL may not run
   * @throws QueryFailedException if it ran and failed, timed out, ran out of memory, or found no
   *     free slot
   */
  QueryResult run(String sql);

  /**
   * @throws QueryFailedException of kind UNAVAILABLE if the database cannot be opened
   */
  DatabaseSchema schema();
}
