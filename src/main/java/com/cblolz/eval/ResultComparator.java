package com.cblolz.eval;

import com.cblolz.query.QueryResult;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Compares the result of the generated SQL with the reference's, as evals/dataset.yaml defines it:
 * every reference column must match a generated column by its values (names are free, extra columns
 * are fine), the rows must be the same (in order only when the order matters), numbers are compared
 * with 2 decimals, and a cut result never matches.
 */
final class ResultComparator {

  /** Column assignments tried before giving up (results are small: this is never reached). */
  private static final int MAX_ASSIGNMENTS = 100_000;

  private static final Pattern NUMBER = Pattern.compile("-?\\d+(\\.\\d+)?");

  private static final String NULL = "∅";

  private ResultComparator() {}

  /**
   * @param matches whether the results are the same
   * @param reason in Portuguese, why not (or what matched)
   */
  record Comparison(boolean matches, String reason) {}

  static Comparison compare(QueryResult expected, QueryResult actual, boolean orderMatters) {
    if (actual.truncated()) {
      return new Comparison(false, "o resultado gerado foi cortado pelos limites do executor");
    }
    List<List<String>> want = canonical(expected.rows());
    List<List<String>> got = canonical(actual.rows());
    if (want.size() != got.size()) {
      return new Comparison(
          false, "esperava %d linha(s), vieram %d".formatted(want.size(), got.size()));
    }
    if (want.isEmpty()) {
      return new Comparison(true, "os dois resultados vieram vazios");
    }
    int wanted = expected.columns().size();
    List<List<Integer>> candidates = new ArrayList<>();
    for (int column = 0; column < wanted; column++) {
      List<String> values = sorted(column(want, column));
      List<Integer> matching = new ArrayList<>();
      for (int other = 0; other < actual.columns().size(); other++) {
        if (values.equals(sorted(column(got, other)))) {
          matching.add(other);
        }
      }
      if (matching.isEmpty()) {
        return new Comparison(
            false,
            "nenhuma coluna gerada tem os valores de '%s'"
                .formatted(expected.columns().get(column).name()));
      }
      candidates.add(matching);
    }
    Search search = new Search(want, got, candidates, orderMatters);
    if (search.find(0, new int[wanted], new boolean[actual.columns().size()])) {
      return new Comparison(true, "mesmo resultado");
    }
    if (orderMatters && search.unorderedMatch) {
      return new Comparison(false, "as linhas certas, mas em outra ordem");
    }
    return new Comparison(false, "as colunas têm os valores certos, mas não nas mesmas linhas");
  }

  /** Text form of a value: numbers with 2 decimals, texts without surrounding spaces. */
  static String canonical(Object value) {
    return switch (value) {
      case null -> NULL;
      case BigDecimal number -> number(number);
      case Double number ->
          number.isNaN() || number.isInfinite() ? number.toString() : decimal(number);
      case Float number ->
          number.isNaN() || number.isInfinite() ? number.toString() : decimal(number);
      case Number number -> number(new BigDecimal(number.toString()));
      case String text ->
          NUMBER.matcher(text.strip()).matches()
              ? number(new BigDecimal(text.strip()))
              : text.strip();
      case Collection<?> list ->
          list.stream()
              .map(ResultComparator::canonical)
              .collect(Collectors.joining(", ", "[", "]"));
      default -> value.toString().strip();
    };
  }

  private static String decimal(Number number) {
    return number(BigDecimal.valueOf(number.doubleValue()));
  }

  private static String number(BigDecimal number) {
    return number.setScale(2, RoundingMode.HALF_UP).toPlainString();
  }

  private static List<List<String>> canonical(List<List<Object>> rows) {
    return rows.stream()
        .map(row -> row.stream().map(ResultComparator::canonical).toList())
        .toList();
  }

  private static List<String> column(List<List<String>> rows, int column) {
    return rows.stream().map(row -> row.get(column)).toList();
  }

  private static List<String> sorted(List<String> values) {
    return values.stream().sorted().toList();
  }

  private static List<String> keys(List<List<String>> rows) {
    return rows.stream().map(row -> String.join("\u0001", row)).toList();
  }

  /** Backtracking over the ways to pick one distinct generated column per reference column. */
  private static final class Search {

    private final List<List<String>> want;
    private final List<List<String>> got;
    private final List<List<Integer>> candidates;
    private final boolean orderMatters;
    private final List<String> wantKeys;
    private final List<String> wantSorted;
    private int tried;
    boolean unorderedMatch;

    Search(
        List<List<String>> want,
        List<List<String>> got,
        List<List<Integer>> candidates,
        boolean orderMatters) {
      this.want = want;
      this.got = got;
      this.candidates = candidates;
      this.orderMatters = orderMatters;
      this.wantKeys = keys(want);
      this.wantSorted = sorted(wantKeys);
    }

    boolean find(int column, int[] chosen, boolean[] used) {
      if (column == candidates.size()) {
        return rowsMatch(chosen);
      }
      for (int candidate : candidates.get(column)) {
        if (used[candidate] || tried >= MAX_ASSIGNMENTS) {
          continue;
        }
        used[candidate] = true;
        chosen[column] = candidate;
        boolean found = find(column + 1, chosen, used);
        used[candidate] = false;
        if (found) {
          return true;
        }
      }
      return false;
    }

    private boolean rowsMatch(int[] chosen) {
      tried++;
      List<List<String>> projected = new ArrayList<>(got.size());
      for (List<String> row : got) {
        List<String> picked = new ArrayList<>(chosen.length);
        for (int column : chosen) {
          picked.add(row.get(column));
        }
        projected.add(picked);
      }
      List<String> gotKeys = keys(projected);
      boolean sameRows = sorted(gotKeys).equals(wantSorted);
      if (!orderMatters) {
        return sameRows;
      }
      unorderedMatch |= sameRows;
      return gotKeys.equals(wantKeys) && want.size() == projected.size();
    }
  }
}
