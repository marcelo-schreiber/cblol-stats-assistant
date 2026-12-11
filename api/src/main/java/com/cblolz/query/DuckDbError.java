package com.cblolz.query;

import java.text.BreakIterator;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * A DuckDB error message, read by its format instead of searched for what to hide. DuckDB writes
 * {@code "<Type> Error: <sentence>"}, then auxiliary lines: suggestions, candidates, the {@code
 * "LINE n:"} pointer, advice ("Possible solutions", {@code SET ...}, links) and figures (memory
 * use).
 *
 * <p>What reaches the model is an allowlist at every level: only the error types in {@link #TYPES}
 * carry a text, and of it only the first sentence of the main line (outside quotes) plus the hint
 * lines in {@link #HINTS}. Any other type gets a fixed text. Whatever DuckDB adds in a new version
 * (a path, a figure, a new piece of advice) stays out by default; a list of what to remove would
 * have to foresee it (RT-005, RT-006, RT-015).
 *
 * <p>The JDBC driver gives no structured error (SQLState is null): the message format is the only
 * stable interface.
 */
final class DuckDbError {

  /** What the executor does with an error. */
  enum Disposition {
    /** The model can fix the query: the filtered text goes back to it. */
    CORRECTABLE,
    MEMORY,
    TIMEOUT,
    /** Nothing the model can act on (I/O, permission, internal): a fixed text. */
    OPAQUE
  }

  /**
   * DuckDB's error types ({@code ExceptionType} in its {@code exception.cpp}) handled by name. A
   * type not listed is {@link Disposition#OPAQUE}.
   */
  private static final Map<String, Disposition> TYPES =
      Map.ofEntries(
          Map.entry("Parser", Disposition.CORRECTABLE),
          Map.entry("Syntax", Disposition.CORRECTABLE),
          Map.entry("Binder", Disposition.CORRECTABLE),
          Map.entry("Catalog", Disposition.CORRECTABLE),
          Map.entry("Conversion", Disposition.CORRECTABLE),
          Map.entry("Out of Range", Disposition.CORRECTABLE),
          Map.entry("Divide by Zero", Disposition.CORRECTABLE),
          Map.entry("Mismatch Type", Disposition.CORRECTABLE),
          Map.entry("Invalid type", Disposition.CORRECTABLE),
          Map.entry("Decimal", Disposition.CORRECTABLE),
          Map.entry("Not implemented", Disposition.CORRECTABLE),
          Map.entry("Invalid Input", Disposition.CORRECTABLE),
          Map.entry("Out of Memory", Disposition.MEMORY),
          Map.entry("INTERRUPT", Disposition.TIMEOUT));

  /**
   * A C++ allocation failure that DuckDB did not wrap: the whole message is the exception's text
   * ({@code std::bad_alloc} on Linux).
   */
  private static final List<String> BARE_ALLOCATION_FAILURES =
      List.of("std::bad_alloc", "bad allocation");

  /** Lines after the main one that help the model fix the query, by how they start. */
  private static final List<String> HINTS =
      List.of("Did you mean", "Candidate bindings:", "Either add it to the GROUP BY list");

  /** Starts the list of function signatures; the signatures follow on tab-indented lines. */
  private static final String CANDIDATE_FUNCTIONS = "Candidate functions:";

  /** Function signatures kept after {@link #CANDIDATE_FUNCTIONS}. */
  static final int MAX_CANDIDATE_FUNCTIONS = 8;

  /** Characters kept of each quoted value (RT-015). */
  static final int MAX_LITERAL_CHARS = 60;

  /** Characters of the message read at all: the quoted values are already cut by then. */
  private static final int MAX_READ_CHARS = 16 * 1024;

  private static final String SEPARATOR = " Error: ";

  private final String type;
  private final Disposition disposition;
  private final String body;

  private DuckDbError(String type, Disposition disposition, String body) {
    this.type = type;
    this.disposition = disposition;
    this.body = body;
  }

  /** Reads a message from the JDBC driver ({@code "<Type> Error: ..."}). */
  static DuckDbError parse(String message) {
    String text = String.valueOf(message);
    if (BARE_ALLOCATION_FAILURES.contains(text.strip())) {
      return new DuckDbError("Out of Memory", Disposition.MEMORY, "");
    }
    int separator = text.indexOf(SEPARATOR);
    if (separator < 0) {
      return new DuckDbError("", Disposition.OPAQUE, "");
    }
    String type = text.substring(0, separator);
    Disposition disposition = TYPES.getOrDefault(type, Disposition.OPAQUE);
    return new DuckDbError(type, disposition, text.substring(separator + SEPARATOR.length()));
  }

  /**
   * Reads a parser error from {@code json_serialize_sql}, which gives the type apart ({@code
   * error_type}) and the message without the {@code "Parser Error: "} prefix.
   */
  static DuckDbError parser(String message) {
    return new DuckDbError("Parser", Disposition.CORRECTABLE, String.valueOf(message));
  }

  Disposition disposition() {
    return disposition;
  }

  /**
   * What the model may see: for a {@link Disposition#CORRECTABLE} error, {@link
   * QueryProblem.Code#DUCKDB} with the type, the first sentence of the main line and the hint
   * lines, on one line, with every quoted value cut; otherwise {@link
   * QueryProblem.Code#DUCKDB_OPAQUE}, without any of DuckDB's text. The caller has its own problems
   * for memory and time.
   */
  QueryProblem problem() {
    String text = text();
    return text == null
        ? QueryProblem.of(QueryProblem.Code.DUCKDB_OPAQUE)
        : QueryProblem.of(QueryProblem.Code.DUCKDB, text);
  }

  /** The filtered text of a correctable error, or null. */
  String text() {
    if (disposition != Disposition.CORRECTABLE) {
      return null;
    }
    String shortened = shortenLiterals(body, MAX_LITERAL_CHARS);
    if (shortened.length() > MAX_READ_CHARS) {
      shortened = shortened.substring(0, MAX_READ_CHARS);
    }
    List<String> lines = shortened.lines().toList();
    List<String> kept = new ArrayList<>();
    kept.add(type + SEPARATOR + firstSentence(lines.isEmpty() ? "" : lines.getFirst()));
    int signatures = -1;
    for (String line : lines.subList(Math.min(1, lines.size()), lines.size())) {
      String stripped = line.strip();
      if (signatures >= 0 && line.startsWith("\t") && !stripped.isEmpty()) {
        if (signatures++ < MAX_CANDIDATE_FUNCTIONS) {
          kept.add(stripped);
        }
        continue;
      }
      signatures = -1;
      if (stripped.startsWith(CANDIDATE_FUNCTIONS)) {
        kept.add(CANDIDATE_FUNCTIONS);
        signatures = 0;
      } else if (HINTS.stream().anyMatch(stripped::startsWith)) {
        kept.add(stripped);
      }
    }
    return WorkerProtocol.oneLine(String.join(" ", kept), WorkerProtocol.MAX_DETAIL_CHARS);
  }

  /**
   * The text up to the first sentence boundary outside quotes, found by the JDK's sentence
   * iterator: a value such as {@code 'a. b'} does not end the sentence.
   */
  static String firstSentence(String line) {
    BreakIterator sentences = BreakIterator.getSentenceInstance(Locale.ROOT);
    sentences.setText(line);
    for (int end = sentences.next(); end != BreakIterator.DONE; end = sentences.next()) {
      if (outsideQuotes(line, end)) {
        return line.substring(0, end).strip();
      }
    }
    return line.strip();
  }

  private static boolean outsideQuotes(String text, int end) {
    char open = 0;
    for (int i = 0; i < end; i++) {
      char c = text.charAt(i);
      if (open == 0 && (c == '\'' || c == '"')) {
        open = c;
      } else if (c == open) {
        open = 0;
      }
    }
    return open == 0;
  }

  /** Cuts each text between single quotes to {@code max} characters, closing it with "…'". */
  static String shortenLiterals(String text, int max) {
    StringBuilder out = new StringBuilder(Math.min(text.length(), 4 * 1024));
    int inside = -1;
    for (int i = 0; i < text.length(); i++) {
      char c = text.charAt(i);
      if (c == '\'') {
        if (inside > max) {
          out.append('…');
        }
        inside = inside < 0 ? 0 : -1;
        out.append(c);
      } else if (inside < 0) {
        out.append(c);
      } else if (inside++ < max) {
        out.append(c);
      }
    }
    if (inside > max) {
      out.append('…');
    }
    return out.toString();
  }
}
