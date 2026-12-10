package com.cblolz.eval;

import static com.cblolz.eval.EvalTestSupport.result;
import static org.assertj.core.api.Assertions.assertThat;

import com.cblolz.eval.ResultComparator.Comparison;
import com.cblolz.query.QueryResult;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

class ResultComparatorTest {

  private static final QueryResult TIE =
      result(
          List.of("champion", "picks"),
          List.of(row("Taliyah", 8L), row("Xin Zhao", 8L), row("Alistar", 8L)));

  private static List<Object> row(Object... values) {
    return Arrays.asList(values);
  }

  private static Comparison compare(QueryResult expected, QueryResult actual) {
    return ResultComparator.compare(expected, actual, false);
  }

  @Test
  void matchesTheSameRowsInAnyOrderWithOtherColumnNames() {
    QueryResult actual =
        result(
            List.of("campeao", "escolhas"),
            List.of(row("Alistar", 8), row("Taliyah", 8), row("Xin Zhao", 8)));

    assertThat(compare(TIE, actual)).isEqualTo(new Comparison(true, "mesmo resultado"));
  }

  @Test
  void allowsExtraColumnsInAnyPosition() {
    QueryResult actual =
        result(
            List.of("picks", "games", "name"),
            List.of(row(8, 29, "Xin Zhao"), row(8, 29, "Alistar"), row(8, 29, "Taliyah")));

    assertThat(compare(TIE, actual).matches()).isTrue();
  }

  @Test
  void aMissingTiedRowIsWrong() {
    QueryResult limited = result(List.of("champion", "picks"), List.of(row("Taliyah", 8)));

    assertThat(compare(TIE, limited))
        .isEqualTo(new Comparison(false, "esperava 3 linha(s), vieram 1"));
  }

  @Test
  void aMissingColumnIsWrong() {
    QueryResult namesOnly =
        result(List.of("champion"), List.of(row("Taliyah"), row("Xin Zhao"), row("Alistar")));

    assertThat(compare(TIE, namesOnly).reason())
        .isEqualTo("nenhuma coluna gerada tem os valores de 'picks'");
  }

  @Test
  void valuesMustStayOnTheSameRows() {
    QueryResult expected = result(List.of("p", "n"), List.of(row("a", 1), row("b", 2)));
    QueryResult swapped = result(List.of("p", "n"), List.of(row("a", 2), row("b", 1)));

    assertThat(compare(expected, swapped).reason())
        .isEqualTo("as colunas têm os valores certos, mas não nas mesmas linhas");
  }

  @Test
  void picksTheRightColumnWhenSeveralHaveTheSameValues() {
    QueryResult expected = result(List.of("p", "n"), List.of(row("a", 1), row("b", 2)));
    QueryResult actual = result(List.of("x", "p", "y"), List.of(row(2, "a", 1), row(1, "b", 2)));

    assertThat(compare(expected, actual).matches()).isTrue();
  }

  @Test
  void orderCountsOnlyWhenItMatters() {
    QueryResult expected = result(List.of("p", "n"), List.of(row("a", 3), row("b", 2)));
    QueryResult reversed = result(List.of("p", "n"), List.of(row("b", 2), row("a", 3)));

    assertThat(ResultComparator.compare(expected, reversed, false).matches()).isTrue();
    assertThat(ResultComparator.compare(expected, reversed, true))
        .isEqualTo(new Comparison(false, "as linhas certas, mas em outra ordem"));
    assertThat(ResultComparator.compare(expected, expected, true).matches()).isTrue();
  }

  @Test
  void comparesNumbersWithTwoDecimalsWhateverTheirType() {
    QueryResult expected =
        result(List.of("a", "b", "c", "d"), List.of(row(23L, new BigDecimal("50.52"), 5.29, 0)));
    QueryResult actual =
        result(
            List.of("a", "b", "c", "d"),
            List.of(row(new BigDecimal("23.0"), 50.5151, "5.2857", BigInteger.ZERO)));

    assertThat(compare(expected, actual).matches()).isTrue();
    QueryResult roundedOnce = result(List.of("a", "b", "c", "d"), List.of(row(23, 50.5, 5.29, 0)));
    assertThat(compare(expected, roundedOnce).matches()).isFalse();
  }

  @Test
  void canonicalFormsOfValues() {
    assertThat(ResultComparator.canonical(null)).isEqualTo("∅");
    assertThat(ResultComparator.canonical(true)).isEqualTo("true");
    assertThat(ResultComparator.canonical("  LOUD ")).isEqualTo("LOUD");
    assertThat(ResultComparator.canonical(" 12 ")).isEqualTo("12.00");
    assertThat(ResultComparator.canonical(1.5f)).isEqualTo("1.50");
    assertThat(ResultComparator.canonical(Double.NaN)).isEqualTo("NaN");
    assertThat(ResultComparator.canonical(List.of("a", 2))).isEqualTo("[a, 2.00]");
    assertThat(ResultComparator.canonical(java.time.LocalDate.of(2025, 1, 25)))
        .isEqualTo("2025-01-25");
  }

  @Test
  void emptyResultsMatchAndACutResultNeverDoes() {
    QueryResult empty = result(List.of("id"), List.of());
    assertThat(compare(empty, result(List.of("n"), List.of())).matches()).isTrue();

    QueryResult cut =
        result(
            List.of("champion", "picks"),
            List.of(row("Taliyah", 8), row("Xin Zhao", 8), row("Alistar", 8)),
            Set.of(QueryResult.Truncation.ROWS));
    assertThat(compare(TIE, cut).reason()).contains("cortado");
  }
}
