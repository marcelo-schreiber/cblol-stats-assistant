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
      champion.put("ddragon_key", "KSante");
      champion.put("name", "K'Sante");
      champion.put("title", null);
      champion.put("classes", List.of("Tank", "Fighter"));
      writer.insert("champions", List.of(champion));
      writer.checkpoint();
      assertThat(writer.rowCounts()).containsEntry("champions", 1L);
    }

    assertThat(
            TransformerTest.query(db, "SELECT name, list_contains(classes, 'Tank') FROM champions"))
        .containsExactly(List.of("K'Sante", "true"));
  }

  @Test
  void rejectsRowsThatDoNotMatchTheSchema() throws Exception {
    try (DuckDbWriter writer =
        new DuckDbWriter(dir.resolve("t.duckdb").toString(), new ObjectMapper())) {
      writer.runScript("/db/schema.sql");

      assertThatThrownBy(() -> writer.insert("champions", List.of(Map.of("id", 1))))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining("champions");
      assertThatThrownBy(() -> writer.insert("does_not_exist", List.of(Map.of("id", 1))))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining("Unknown table");
    }
  }
}
