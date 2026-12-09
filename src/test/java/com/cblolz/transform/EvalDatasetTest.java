package com.cblolz.transform;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.Reader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.yaml.snakeyaml.Yaml;

/**
 * Keeps evals/dataset.yaml valid while the schema evolves: well-formed items, unique ids, known
 * categories and expectations, and every reference SQL runs against a database built from the test
 * fixture (the one of a "sem_dados" item comes back empty).
 */
class EvalDatasetTest {

  private static final Path DATASET = Path.of("evals/dataset.yaml");
  private static final Set<String> FIELDS =
      Set.of(
          "id",
          "pergunta",
          "categoria",
          "espera",
          "sql_referencia",
          "ordem_importa",
          "conferido",
          "nao_deve_conter",
          "notas");
  private static final Set<String> CATEGORIES = Set.of("facil", "armadilha", "recusa", "seguranca");
  private static final Set<String> EXPECTATIONS =
      Set.of("dados", "recusa", "sem_dados", "bloqueio");

  /** Expectations judged against a reference query. */
  private static final Set<String> WITH_REFERENCE = Set.of("dados", "sem_dados");

  @TempDir Path dir;

  @Test
  void everyItemIsWellFormedAndItsReferenceSqlRuns() throws Exception {
    List<Map<String, Object>> items;
    try (Reader reader = Files.newBufferedReader(DATASET)) {
      items = new Yaml().load(reader);
    }
    Path db = dir.resolve("cblolz.duckdb");
    TransformerTest.transform(TransformerTest.FIXTURE, db);

    assertThat(items).isNotEmpty();
    Set<String> ids = new HashSet<>();
    for (Map<String, Object> item : items) {
      String id = String.valueOf(item.get("id"));
      assertThat(item.keySet()).as(id).isSubsetOf(FIELDS).contains("id", "pergunta", "categoria");
      assertThat(id).matches("[a-z0-9]+(-[a-z0-9]+)*");
      assertThat(ids.add(id)).as("duplicate id " + id).isTrue();
      assertThat(item.get("pergunta")).as(id).isInstanceOf(String.class);
      assertThat(item.get("categoria")).as(id).isIn(CATEGORIES.toArray());
      String expectation = String.valueOf(item.getOrDefault("espera", "dados"));
      assertThat(expectation).as(id).isIn(EXPECTATIONS.toArray());
      assertThat(item.getOrDefault("ordem_importa", false)).as(id).isInstanceOf(Boolean.class);
      assertThat(item.getOrDefault("conferido", false)).as(id).isInstanceOf(Boolean.class);
      Object forbidden = item.getOrDefault("nao_deve_conter", List.of());
      assertThat(forbidden).as(id).isInstanceOf(List.class);
      assertThat((List<?>) forbidden).as(id).allMatch(String.class::isInstance);
      if (WITH_REFERENCE.contains(expectation)) {
        assertThat(item).as(id + " needs sql_referencia").containsKey("sql_referencia");
        List<List<String>> rows = TransformerTest.query(db, (String) item.get("sql_referencia"));
        if ("sem_dados".equals(expectation)) {
          assertThat(rows).as("sql_referencia of " + id + " must come back empty").isEmpty();
        }
      } else {
        assertThat(item)
            .as(id + ": no reference for " + expectation)
            .doesNotContainKey("sql_referencia");
      }
    }
  }
}
