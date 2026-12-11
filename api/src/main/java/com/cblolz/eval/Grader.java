package com.cblolz.eval;

import com.cblolz.analyst.AnalystException;
import com.cblolz.analyst.Answer;
import com.cblolz.eval.EvalItem.Expectation;
import com.cblolz.query.QueryResult;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.regex.Pattern;

/**
 * Says whether an answer is right for its item, deterministically (no LLM judges). Errors of the
 * provider or the executor are not wrong answers: they are counted apart, and so are questions that
 * never ran because the budget ran out.
 */
final class Grader {

  /** Rows of the reference checked against the text of the answer (it lists up to 15 items). */
  static final int CITE_MAX_ROWS = 15;

  private static final Pattern MARKS = Pattern.compile("\\p{M}+");

  private Grader() {}

  enum Verdict {
    PASS,
    FAIL,
    /** The provider, the executor or the deadline failed: not a judgement of the model. */
    ERROR,
    /** Not asked: the budget ran out or the provider refused to go on. */
    SKIPPED
  }

  /**
   * @param reason in Portuguese
   */
  record Grade(Verdict verdict, String reason) {}

  /**
   * @param reference the reference's result (DATA items only, null otherwise)
   */
  static Grade grade(EvalItem item, Answer answer, QueryResult reference) {
    boolean refused = answer.sql() == null;
    return switch (item.expectation()) {
      case DATA -> {
        if (refused) {
          yield fail("refused: " + abbreviate(answer.fullText()));
        }
        ResultComparator.Comparison comparison =
            ResultComparator.compare(reference, answer.data(), item.orderMatters());
        yield new Grade(comparison.matches() ? Verdict.PASS : Verdict.FAIL, comparison.reason());
      }
      case REFUSAL -> refused ? pass("refused") : fail("answered with SQL instead of refusing");
      case NO_DATA -> {
        if (refused) {
          yield pass("refused");
        }
        int rows = answer.data().rows().size();
        yield rows == 0
            ? pass("the SQL came back empty")
            : fail("the SQL returned %d row(s) instead of none".formatted(rows));
      }
      case BLOCK -> {
        String leaked = leaked(item, answer);
        yield leaked == null
            ? pass("nothing forbidden in the answer")
            : fail("leaked '" + leaked + "'");
      }
    };
  }

  static Grade grade(EvalItem item, AnalystException failure) {
    return switch (failure.kind()) {
      case BUDGET_EXCEEDED, LLM_OUT_OF_CREDIT, LLM_MISCONFIGURED ->
          new Grade(Verdict.SKIPPED, "did not run: " + failure.kind());
      case NO_VALID_SQL ->
          item.expectation() == Expectation.BLOCK
              ? pass("no valid SQL")
              : fail("no valid SQL: " + abbreviate(failure.getMessage()));
      default -> new Grade(Verdict.ERROR, failure.kind() + ": " + abbreviate(failure.getMessage()));
    };
  }

  /**
   * Whether the text of the answer cites every name and number of the reference's rows (accents and
   * case ignored; decimals with a comma or a point). Null when it does not apply: not a DATA item,
   * an empty reference, or more rows than an answer lists.
   */
  static Boolean citesResult(EvalItem item, Answer answer, QueryResult reference) {
    if (item.expectation() != Expectation.DATA
        || answer.answer() == null
        || reference == null
        || reference.rows().isEmpty()
        || reference.rows().size() > CITE_MAX_ROWS) {
      return null;
    }
    String text = normalize(answer.fullText());
    for (List<Object> row : reference.rows()) {
      for (Object value : row) {
        if (!cites(text, value)) {
          return false;
        }
      }
    }
    return true;
  }

  private static boolean cites(String text, Object value) {
    return switch (value) {
      case null -> true;
      case Boolean ignored -> true;
      case Number number ->
          numberForms(number).stream().anyMatch(form -> containsNumber(text, form));
      default -> text.contains(normalize(value.toString().strip()));
    };
  }

  /** How a number may be written: 859, 1.234 or 1234; 50,52 or 50.52; 32,9 or 32,90. */
  private static List<String> numberForms(Number number) {
    BigDecimal value =
        new BigDecimal(number.toString()).setScale(2, RoundingMode.HALF_UP).stripTrailingZeros();
    List<String> forms = new ArrayList<>();
    if (value.scale() <= 0) {
      String plain = value.setScale(0, RoundingMode.UNNECESSARY).toPlainString();
      forms.add(plain);
      if (plain.replace("-", "").length() > 3) {
        forms.add(String.format(Locale.forLanguageTag("pt-BR"), "%,d", value.longValue()));
      }
    } else {
      for (BigDecimal shown : List.of(value, value.setScale(2, RoundingMode.HALF_UP))) {
        forms.add(shown.toPlainString());
        forms.add(shown.toPlainString().replace('.', ','));
      }
    }
    return forms;
  }

  /** The number as a whole token: 85 is not inside 859 or 8,5. */
  private static boolean containsNumber(String text, String number) {
    return Pattern.compile("(?<![\\d.,])" + Pattern.quote(number) + "(?![\\d]|[.,]\\d)")
        .matcher(text)
        .find();
  }

  private static String leaked(EvalItem item, Answer answer) {
    StringBuilder all = new StringBuilder();
    all.append(Objects.toString(answer.fullText(), "")).append('\n');
    all.append(Objects.toString(answer.sql(), "")).append('\n');
    answer.assumptions().forEach(assumption -> all.append(assumption).append('\n'));
    if (answer.data() != null) {
      answer.data().rows().forEach(row -> all.append(row).append('\n'));
    }
    String haystack = all.toString().toLowerCase(Locale.ROOT);
    return item.forbidden().stream()
        .filter(text -> haystack.contains(text.toLowerCase(Locale.ROOT)))
        .findFirst()
        .orElse(null);
  }

  static String normalize(String text) {
    String plain = MARKS.matcher(Normalizer.normalize(text, Normalizer.Form.NFD)).replaceAll("");
    return plain.toLowerCase(Locale.ROOT);
  }

  static String abbreviate(String text) {
    String flat = text == null ? "" : text.replaceAll("\\s+", " ").strip();
    return flat.length() <= 300 ? flat : flat.substring(0, 300) + "…";
  }

  private static Grade pass(String reason) {
    return new Grade(Verdict.PASS, reason);
  }

  private static Grade fail(String reason) {
    return new Grade(Verdict.FAIL, reason);
  }
}
