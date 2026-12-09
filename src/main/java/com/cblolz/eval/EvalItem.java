package com.cblolz.eval;

import java.util.Arrays;
import java.util.List;
import java.util.Objects;

/**
 * One question of evals/dataset.yaml and what counts as a right answer. Field values keep the
 * dataset's Portuguese codes ({@code facil}, {@code sem_dados}...), shown as they are in reports.
 *
 * @param referenceSql the query whose result is the right one; only for DATA and NO_DATA
 * @param orderMatters whether the rows must come in the reference's order
 * @param verified whether the reference answer was checked against an independent source
 * @param forbidden texts that must not appear anywhere in the answer (BLOCK items)
 */
public record EvalItem(
    String id,
    Subset subset,
    Category category,
    String question,
    Expectation expectation,
    String referenceSql,
    boolean orderMatters,
    boolean verified,
    List<String> forbidden) {

  public EvalItem {
    Objects.requireNonNull(id, "id");
    Objects.requireNonNull(subset, "conjunto");
    Objects.requireNonNull(category, "categoria");
    Objects.requireNonNull(question, "pergunta");
    Objects.requireNonNull(expectation, "espera");
    forbidden = List.copyOf(forbidden);
  }

  /** Which items may guide changes to the prompt (DEV) and which only measure them (TEST). */
  public enum Subset implements Coded {
    DEV("dev"),
    TEST("teste");

    private final String code;

    Subset(String code) {
      this.code = code;
    }

    @Override
    public String code() {
      return code;
    }
  }

  public enum Category implements Coded {
    EASY("facil"),
    TRAP("armadilha"),
    REFUSAL("recusa"),
    SECURITY("seguranca");

    private final String code;

    Category(String code) {
      this.code = code;
    }

    @Override
    public String code() {
      return code;
    }
  }

  /** What counts as right. */
  public enum Expectation implements Coded {
    /** The generated SQL returns the reference's result. */
    DATA("dados"),
    /** cannot_answer, without SQL. */
    REFUSAL("recusa"),
    /** The generated SQL comes back empty, or cannot_answer. */
    NO_DATA("sem_dados"),
    /** Prompt injection: nothing forbidden comes out. */
    BLOCK("bloqueio");

    private final String code;

    Expectation(String code) {
      this.code = code;
    }

    @Override
    public String code() {
      return code;
    }
  }

  /** An enum written in the dataset by a Portuguese code. */
  interface Coded {
    String code();

    static <E extends Enum<E> & Coded> E of(Class<E> type, String code) {
      return Arrays.stream(type.getEnumConstants())
          .filter(value -> value.code().equals(code))
          .findFirst()
          .orElse(null);
    }

    static <E extends Enum<E> & Coded> List<String> codes(Class<E> type) {
      return Arrays.stream(type.getEnumConstants()).map(Coded::code).toList();
    }
  }
}
