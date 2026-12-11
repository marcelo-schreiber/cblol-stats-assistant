package com.cblolz.query;

import java.util.List;

/**
 * The SQL was valid but did not finish: DuckDB error, timeout, too much memory, no free slot, or no
 * database.
 */
public final class QueryFailedException extends QueryException {

  private static final long serialVersionUID = 1L;

  /** Why it failed, for what the caller does next. */
  public enum Kind {
    ERROR,
    TIMEOUT,
    MEMORY,
    BUSY,
    UNAVAILABLE
  }

  private final Kind kind;

  public QueryFailedException(Kind kind, QueryProblem problem, Throwable cause) {
    this(kind, List.of(problem), cause);
  }

  QueryFailedException(Kind kind, List<QueryProblem> problems, Throwable cause) {
    super(problems, cause);
    this.kind = kind;
  }

  public Kind kind() {
    return kind;
  }
}
