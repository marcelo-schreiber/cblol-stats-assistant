package com.cblolz.analyst;

import static org.assertj.core.api.Assertions.assertThat;

import com.cblolz.query.QueryFailedException;
import com.cblolz.query.QueryProblem;
import com.cblolz.query.QueryProblem.Code;
import com.cblolz.query.QueryRejectedException;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.List;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/** The Portuguese the LLM and the user read about a query, and only here. */
class QueryFeedbackTest {

  @Test
  void everyProblemHasASentenceWithItsArguments() {
    for (Code code : Code.values()) {
      List<String> args = Collections.nCopies(code.arity(), "ARG" + code.ordinal());
      String text = QueryFeedback.forModel(new QueryProblem(code, args));
      assertThat(text).as(code.name()).isNotBlank().doesNotContain("%s", "%d");
      for (String arg : args) {
        assertThat(text).as(code.name()).contains(arg);
      }
    }
  }

  @Test
  void problemsAreSentencesJoinedOnceAndCapped() {
    QueryRejectedException e =
        new QueryRejectedException(
            List.of(
                QueryProblem.of(Code.FUNCTION, "getenv"),
                QueryProblem.of(Code.FUNCTION, "getenv"),
                QueryProblem.of(Code.TABLE, "secrets")));

    assertThat(QueryFeedback.forModel(e))
        .isEqualTo(
            "A função getenv não está entre as funções permitidas (agregações, janelas,"
                + " matemática, texto, datas e listas comuns). A tabela secrets não existe ou não"
                + " é permitida.");
    // The limit was missing from this sentence before ("mais de %d caracteres").
    assertThat(QueryFeedback.forModel(QueryProblem.of(Code.LITERALS_TOO_LONG, 200)))
        .contains("mais de 200 caracteres");

    List<QueryProblem> long_ = new java.util.ArrayList<>();
    for (int i = 0; i < 10; i++) {
      long_.add(QueryProblem.of(Code.DUCKDB, "x".repeat(400) + i));
    }
    assertThat(QueryFeedback.forModel(new QueryRejectedException(long_)))
        .hasSize(QueryFeedback.MAX_FOR_MODEL_CHARS + 1);
  }

  @Test
  void theUserGetsAGenericSentencePerKind() {
    assertThat(QueryFeedback.forUser(new QueryRejectedException(Code.FUNCTION, "getenv")))
        .isEqualTo(AnalystException.Kind.NO_VALID_SQL.userMessage());
    for (QueryFailedException.Kind kind : QueryFailedException.Kind.values()) {
      assertThat(
              QueryFeedback.forUser(
                  new QueryFailedException(kind, QueryProblem.of(Code.DUCKDB, "/secret"), null)))
          .as(kind.name())
          .isNotBlank()
          .doesNotContain("/secret");
    }
  }

  /** The query layer says what went wrong; it never words it for the model or the user. */
  @Test
  void theQueryPackageHasNoPortugueseText() throws IOException {
    Pattern portuguese = Pattern.compile("\"[^\"]*[ãáéíóúçõêâà][^\"]*\"");
    try (Stream<Path> files = Files.list(Path.of("src/main/java/com/cblolz/query"))) {
      for (Path file : files.toList()) {
        for (String line : Files.readAllLines(file)) {
          String code = line.strip();
          if (code.startsWith("//") || code.startsWith("*") || code.startsWith("/*")) {
            continue;
          }
          assertThat(portuguese.matcher(code).find()).as(file + ": " + code).isFalse();
        }
      }
    }
  }
}
