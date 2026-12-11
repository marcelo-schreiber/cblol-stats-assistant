package com.cblolz.query;

import java.util.List;

/** The SQL was refused before running: not a single SELECT, or it touches something not allowed. */
public final class QueryRejectedException extends QueryException {

  private static final long serialVersionUID = 1L;

  public QueryRejectedException(List<QueryProblem> problems) {
    super(problems, null);
  }

  public QueryRejectedException(QueryProblem.Code code, Object... args) {
    this(List.of(QueryProblem.of(code, args)));
  }
}
