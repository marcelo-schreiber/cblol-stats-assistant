package com.cblolz.query;

import static org.assertj.core.api.Assertions.assertThat;

import com.cblolz.query.DuckDbError.Disposition;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Messages as DuckDB 2.0 writes them, taken from the JDBC driver. */
class DuckDbErrorTest {

  @Test
  void typesAreReadFromTheMessageFormat() {
    assertThat(DuckDbError.parse("INTERRUPT Error: Interrupted!").disposition())
        .isEqualTo(Disposition.TIMEOUT);
    assertThat(
            DuckDbError.parse("Out of Memory Error: failed to allocate data of size 64.0 MiB")
                .disposition())
        .isEqualTo(Disposition.MEMORY);
    assertThat(DuckDbError.parse("std::bad_alloc").disposition()).isEqualTo(Disposition.MEMORY);
    assertThat(DuckDbError.parse("Binder Error: x").disposition())
        .isEqualTo(Disposition.CORRECTABLE);
  }

  /** What helps the model fix the query stays: the sentence, suggestions and candidates. */
  @Test
  void theMainSentenceAndTheHintsReachTheModel() {
    assertThat(
            DuckDbError.parse(
                    "Binder Error: Referenced column \"nme\" not found in FROM clause!\n"
                        + "Candidate bindings: \"name\"\n\nLINE 1: SELECT nme FROM players\n"
                        + "               ^^^")
                .detailForModel())
        .isEqualTo(
            "Binder Error: Referenced column \"nme\" not found in FROM clause! Candidate bindings:"
                + " \"name\"");
    assertThat(
            DuckDbError.parse(
                    "Catalog Error: Table with name playrs does not exist!\n"
                        + "Did you mean \"players\"?\n\nLINE 1: SELECT * FROM playrs")
                .detailForModel())
        .isEqualTo(
            "Catalog Error: Table with name playrs does not exist! Did you mean \"players\"?");
    assertThat(
            DuckDbError.parse(
                    "Binder Error: column \"name\" must appear in the GROUP BY clause or must be"
                        + " part of an aggregate function.\nEither add it to the GROUP BY list,"
                        + " or use ANY_VALUE(\"name\") if the exact value of \"name\" is not"
                        + " important.\n\nLINE 1: SELECT name, count(*) FROM players")
                .detailForModel())
        .contains("must appear in the GROUP BY", "ANY_VALUE(\"name\")")
        .doesNotContain("LINE");
  }

  @Test
  void candidateFunctionsAreKeptUpToALimit() {
    StringBuilder message =
        new StringBuilder(
            "Binder Error: No function matches the given name and argument types"
                + " 'sum(VARCHAR)'. You might need to add explicit type casts.\n"
                + "\tCandidate functions:\n");
    for (int i = 0; i < 20; i++) {
      message.append("\tsum(arg T").append(i).append(") -> T").append(i).append('\n');
    }
    message.append("\n\nLINE 1: SELECT sum(name) FROM players");

    String detail = DuckDbError.parse(message.toString()).detailForModel();

    assertThat(detail)
        .startsWith("Binder Error: No function matches the given name and argument types")
        .contains("Candidate functions: sum(arg T0) -> T0")
        .contains("sum(arg T" + (DuckDbError.MAX_CANDIDATE_FUNCTIONS - 1) + ")")
        .doesNotContain("sum(arg T" + DuckDbError.MAX_CANDIDATE_FUNCTIONS + ")", "LINE");
  }

  /**
   * RT-005: advice that would lead the model to SET statements, links and memory figures. Not
   * searched for: only the first sentence and the listed hint lines are kept.
   */
  @ParameterizedTest
  @ValueSource(
      strings = {
        "Out of Range Error: Overflow in division of 1 / 0. Use TRY(...) to return NULL for this"
            + " expression, or SET error_on_division_by_zero=false to return NULL for all"
            + " divisions by zero.",
        "Invalid Input Error: More than one row returned by a subquery used as an expression -"
            + " scalar subqueries can only return a single row.\n\nUse \"SET"
            + " scalar_subquery_error_on_multiple_rows=false\" to revert to previous behavior.",
        "Conversion Error: Could not convert string 'x' to INT32\n\nPossible solutions:\n"
            + "* Increasing the memory limit (SET memory_limit='...GB')\n\n"
            + "See also https://duckdb.org/docs/current/guides/performance/how_to_tune_workloads",
      })
  void adviceLinksAndFiguresAreLeftOut(String message) {
    String detail = DuckDbError.parse(message).detailForModel();

    assertThat(detail).doesNotContain("SET", "http", "See also", "Possible").contains(" Error: ");
  }

  /**
   * Types the model cannot act on never pass their text: an I/O error names the database file.
   * Neither does a message out of DuckDB's format.
   */
  @ParameterizedTest
  @ValueSource(
      strings = {
        "IO Error: Cannot open file \"/app/data/cblolz.duckdb\": Permission denied",
        "Permission Error: /home/cblolz/.duckdb/extensions",
        "INTERNAL Error: Attempted to access index 3 within vector of size 3",
        "Some New Error: /secret/path (81.1 MiB/122.0 MiB used)",
        "Error: '../../etc/passwd' and /home/user/x.duckdb",
        "Statement was closed",
      })
  void otherTypesGetAFixedText(String message) {
    DuckDbError error = DuckDbError.parse(message);

    assertThat(error.disposition()).isEqualTo(Disposition.OPAQUE);
    assertThat(error.detailForModel()).isEqualTo(DuckDbError.OPAQUE_DETAIL);
  }

  /** RT-006: what the query itself wrote (a URL, a relative path) is not mangled. */
  @Test
  void textTheQueryWroteStaysAsWritten() {
    assertThat(
            DuckDbError.parse(
                    "Conversion Error: Could not convert string 'https://exemplo.com/a/b' to"
                        + " INT32")
                .detailForModel())
        .isEqualTo("Conversion Error: Could not convert string 'https://exemplo.com/a/b' to INT32");
  }

  @Test
  void aSentenceDoesNotEndInsideQuotes() {
    assertThat(DuckDbError.firstSentence("Could not convert string 'a. b! c? d' to INT32. Next."))
        .isEqualTo("Could not convert string 'a. b! c? d' to INT32.");
    assertThat(DuckDbError.firstSentence("syntax error at or near \"ORDER\""))
        .isEqualTo("syntax error at or near \"ORDER\"");
  }

  @Test
  void theParserMessageOfTheValidatorIsReadTheSameWay() {
    assertThat(DuckDbError.parser("syntax error at or near \"ORDER\"").detailForModel())
        .isEqualTo("Parser Error: syntax error at or near \"ORDER\"");
  }

  /** RT-015: a value of megabytes quoted in the message. */
  @Test
  void longQuotedLiteralsAreCut() {
    String big = "x".repeat(10_000);
    assertThat(DuckDbError.shortenLiterals("a '" + big + "' b 'ok'", 5))
        .isEqualTo("a 'xxxxx…' b 'ok'");
    assertThat(DuckDbError.shortenLiterals("open '" + big, 3)).isEqualTo("open 'xxx…");
    assertThat(DuckDbError.parse("Conversion Error: '" + big + "'\n" + big).detailForModel())
        .hasSizeLessThanOrEqualTo(WorkerProtocol.MAX_DETAIL_CHARS + 1)
        .doesNotContain("\n");
  }
}
