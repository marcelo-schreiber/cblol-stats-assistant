package com.cblolz.query;

import java.util.List;
import java.util.Objects;

/**
 * One reason a query was refused or failed, as data: a {@link Code} and its arguments. The query
 * layer says what went wrong; it never words it. The sentences the LLM and the user read (in
 * Portuguese) are written by the analyst ({@code com.cblolz.analyst.QueryFeedback}), so changing
 * them never means touching the executor, and the executor stays usable by anything else.
 *
 * <p>Arguments are names, numbers and DuckDB's own filtered error text ({@link Code#DUCKDB}), each
 * kept on one line and cut to {@link WorkerProtocol#MAX_DETAIL_CHARS}: they cross from the worker,
 * and a value DuckDB quotes can be huge (RT-015).
 */
public record QueryProblem(Code code, List<String> args) {

  /** What went wrong, and how many arguments say it. */
  public enum Code {
    /** No SQL at all. */
    EMPTY(0),
    /** The SQL is longer than allowed: its length, the maximum. */
    TOO_LONG(2),
    /** Not a read-only statement. */
    NOT_SELECT(0),
    /** More or fewer than one statement: how many came. */
    STATEMENT_COUNT(1),
    /** A statement that is not a SELECT: its parse-tree type. */
    TOP_NODE(1),
    /** Nested past the depth limit. */
    TOO_DEEP(0),
    /** SHOW, DESCRIBE or SUMMARIZE. */
    SHOW(0),
    /** A FROM of a kind not allowed: the kind. */
    FROM_KIND(1),
    /** A table function other than unnest: its name. */
    TABLE_FUNCTION(1),
    /** WITH RECURSIVE. */
    RECURSIVE_CTE(0),
    /** A CTE marked NOT MATERIALIZED. */
    NOT_MATERIALIZED_CTE(0),
    /** A table not in the schema, or qualified: as written. */
    TABLE(1),
    /** A function not in the allowlist: its name. */
    FUNCTION(1),
    /** An expression kind not in the allowlist: its type. */
    EXPRESSION(1),
    /** An alias past the limit: the limit. */
    ALIAS_TOO_LONG(1),
    /** A quoted literal past the limit: the limit. */
    LITERAL_TOO_LONG(1),
    /** All quoted literals together past the limit: the limit. */
    LITERALS_TOO_LONG(1),
    /** DuckDB refused or failed the query in a way the model can fix: its filtered text. */
    DUCKDB(1),
    /** A parser error near QUALIFY: where QUALIFY goes. */
    QUALIFY_PLACEMENT(0),
    /** DuckDB failed in a way the model cannot act on (I/O, permission, internal). */
    DUCKDB_OPAQUE(0),
    /** The query ran out of memory. */
    MEMORY(0),
    /** The query passed its time: the limit in seconds. */
    TIMEOUT(1),
    /** The worker process died while running the query. */
    WORKER_DIED(0),
    /** Another query's time or memory got the worker replaced. */
    KILLED_BY_OTHER(0),
    /** No free slot in time. */
    NO_SLOT(0),
    /** The waiting thread was interrupted. */
    INTERRUPTED(0),
    /** The database cannot be opened or stopped working. */
    DATABASE_UNAVAILABLE(0),
    /** Something unexpected in the executor. */
    INTERNAL(0);

    private final int arity;

    Code(int arity) {
      this.arity = arity;
    }

    public int arity() {
      return arity;
    }
  }

  public QueryProblem {
    Objects.requireNonNull(code, "code");
    args = args == null ? List.of() : args.stream().map(QueryProblem::safe).toList();
    if (args.size() != code.arity) {
      throw new IllegalArgumentException(
          code + " takes " + code.arity + " argument(s), not " + args.size());
    }
  }

  public static QueryProblem of(Code code, Object... args) {
    return new QueryProblem(code, java.util.Arrays.stream(args).map(String::valueOf).toList());
  }

  /** The argument at {@code index}. */
  public String arg(int index) {
    return args.get(index);
  }

  /** For logs: {@code CODE(arg, ...)}, in English. */
  @Override
  public String toString() {
    return args.isEmpty() ? code.name() : code.name() + "(" + String.join(", ", args) + ")";
  }

  private static String safe(String arg) {
    return WorkerProtocol.oneLine(String.valueOf(arg), WorkerProtocol.MAX_DETAIL_CHARS);
  }
}
