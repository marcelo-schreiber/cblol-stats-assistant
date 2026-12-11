package com.cblolz.query;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.stream.Collectors;

/**
 * A query that could not run, and why, as {@link QueryProblem}s: data, not sentences. The analyst
 * words them for the LLM (to fix its SQL) and for the user; the message is an English summary for
 * the log.
 */
public abstract sealed class QueryException extends RuntimeException
    permits QueryRejectedException, QueryFailedException {

  private static final long serialVersionUID = 1L;

  /** Problems kept per query: a query breaking many rules does not need every one listed. */
  static final int MAX_PROBLEMS = 16;

  @SuppressWarnings("serial") // the problems are records of strings
  private final List<QueryProblem> problems;

  QueryException(List<QueryProblem> problems, Throwable cause) {
    this(distinct(problems), cause, true);
  }

  private QueryException(List<QueryProblem> problems, Throwable cause, boolean unused) {
    super(summary(problems), cause);
    this.problems = problems;
  }

  /** Why, in order, without repeats. Never empty. */
  public List<QueryProblem> problems() {
    return problems;
  }

  /** Whether {@code code} is among the problems. */
  public boolean has(QueryProblem.Code code) {
    return problems.stream().anyMatch(p -> p.code() == code);
  }

  private static List<QueryProblem> distinct(List<QueryProblem> problems) {
    List<QueryProblem> kept = new LinkedHashSet<>(problems).stream().limit(MAX_PROBLEMS).toList();
    if (kept.isEmpty()) {
      return List.of(QueryProblem.of(QueryProblem.Code.INTERNAL));
    }
    return kept;
  }

  private static String summary(List<QueryProblem> problems) {
    return problems.stream().map(QueryProblem::toString).collect(Collectors.joining("; "));
  }
}
