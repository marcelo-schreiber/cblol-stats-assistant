package com.cblolanalista.transform;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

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
 * Keeps evals/dataset.yaml valid while the schema evolves: well-formed items, unique ids, and every
 * reference SQL runs against a database built from the test fixture.
 */
class EvalDatasetTest {

  private static final Path DATASET = Path.of("evals/dataset.yaml");
  private static final Set<String> FIELDS =
      Set.of("id", "pergunta", "sql_referencia", "ordem_importa", "conferido", "notas");

  @TempDir Path dir;

  @Test
  void everyItemIsWellFormedAndItsReferenceSqlRuns() throws Exception {
    List<Map<String, Object>> items;
    try (Reader reader = Files.newBufferedReader(DATASET)) {
      items = new Yaml().load(reader);
    }
    Path db = dir.resolve("cblol.duckdb");
    TransformerTest.transform(TransformerTest.FIXTURE, db);

    assertThat(items).isNotEmpty();
    Set<String> ids = new HashSet<>();
    for (Map<String, Object> item : items) {
      String id = String.valueOf(item.get("id"));
      assertThat(item.keySet())
          .as(id)
          .isSubsetOf(FIELDS)
          .contains("id", "pergunta", "sql_referencia");
      assertThat(id).matches("[a-z0-9]+(-[a-z0-9]+)*");
      assertThat(ids.add(id)).as("duplicate id " + id).isTrue();
      assertThat(item.getOrDefault("ordem_importa", false)).as(id).isInstanceOf(Boolean.class);
      assertThat(item.getOrDefault("conferido", false)).as(id).isInstanceOf(Boolean.class);
      assertThatCode(() -> TransformerTest.query(db, (String) item.get("sql_referencia")))
          .as("sql_referencia of " + id)
          .doesNotThrowAnyException();
    }
  }
}
