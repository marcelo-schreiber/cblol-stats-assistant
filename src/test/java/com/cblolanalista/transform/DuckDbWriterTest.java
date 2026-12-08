package com.cblolanalista.transform;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class DuckDbWriterTest {

  @TempDir Path dir;

  @Test
  void insertsTypedValuesIncludingLists() throws Exception {
    Path db = dir.resolve("t.duckdb");
    try (DuckDbWriter writer = new DuckDbWriter(db.toString(), new ObjectMapper())) {
      writer.runScript("/db/schema.sql");
      Map<String, Object> champion = new LinkedHashMap<>();
      champion.put("id", 897);
      champion.put("chave", "KSante");
      champion.put("nome", "K'Sante");
      champion.put("titulo", null);
      champion.put("classes", List.of("Tank", "Fighter"));
      writer.insert("campeoes", List.of(champion));
      writer.checkpoint();
      assertThat(writer.rowCounts()).containsEntry("campeoes", 1L);
    }

    assertThat(
            TransformerTest.query(db, "SELECT nome, list_contains(classes, 'Tank') FROM campeoes"))
        .containsExactly(List.of("K'Sante", "true"));
  }

  @Test
  void rejectsRowsThatDoNotMatchTheSchema() throws Exception {
    try (DuckDbWriter writer =
        new DuckDbWriter(dir.resolve("t.duckdb").toString(), new ObjectMapper())) {
      writer.runScript("/db/schema.sql");

      assertThatThrownBy(() -> writer.insert("campeoes", List.of(Map.of("id", 1))))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining("campeoes");
      assertThatThrownBy(() -> writer.insert("nao_existe", List.of(Map.of("id", 1))))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining("Unknown table");
    }
  }
}
