package com.cblolz.transform;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.cblolz.transform.Tables.Champions;
import com.cblolz.transform.Tables.Items;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class DuckDbWriterTest {

  @TempDir Path dir;

  private static Row ksante() {
    return Champions.TABLE
        .row()
        .set(Champions.ID, 897)
        .set(Champions.DDRAGON_KEY, "KSante")
        .set(Champions.NAME, "K'Sante")
        .set(Champions.TITLE, null)
        .set(Champions.CLASSES, List.of("Tank", "Fighter"));
  }

  @Test
  void insertsTypedValuesIncludingLists() throws Exception {
    Path db = dir.resolve("t.duckdb");
    try (DuckDbWriter writer = new DuckDbWriter(db.toString())) {
      writer.runScript("/db/schema.sql");
      writer.insert(Champions.TABLE, List.of(ksante()));
      writer.checkpoint();
      assertThat(writer.rowCounts()).containsEntry("champions", 1L);
    }

    assertThat(
            TransformerTest.query(db, "SELECT name, list_contains(classes, 'Tank') FROM champions"))
        .containsExactly(List.of("K'Sante", "true"));
  }

  /** Every table definition matches db/schema.sql: names, order and types. */
  @Test
  void everyTableMatchesTheSchema() throws Exception {
    try (DuckDbWriter writer = new DuckDbWriter(dir.resolve("t.duckdb").toString())) {
      writer.runScript("/db/schema.sql");
      for (Table table : Tables.ALL) {
        writer.check(table);
      }
      assertThat(Tables.ALL.stream().map(Table::name))
          .containsExactlyInAnyOrderElementsOf(
              writer.rowCounts().keySet().stream()
                  .filter(name -> Tables.ALL.stream().anyMatch(t -> t.name().equals(name)))
                  .toList());
    }
  }

  @Test
  void rejectsRowsThatDoNotMatchTheSchema() throws Exception {
    try (DuckDbWriter writer = new DuckDbWriter(dir.resolve("t.duckdb").toString())) {
      writer.runScript("/db/schema.sql");

      // A column left out.
      Row incomplete = Champions.TABLE.row().set(Champions.ID, 1);
      assertThatThrownBy(() -> writer.insert(Champions.TABLE, List.of(incomplete)))
          .isInstanceOf(IllegalStateException.class)
          .hasMessageContaining("champions misses [ddragon_key, name, title, classes]");
      // NULL in a NOT NULL column.
      Row nullName = ksante().set(Champions.NAME, null);
      assertThatThrownBy(() -> writer.insert(Champions.TABLE, List.of(nullName)))
          .isInstanceOf(IllegalStateException.class)
          .hasMessageContaining("champions.name is NOT NULL");
      // A column of another table, and a row given for another table.
      assertThatThrownBy(() -> Champions.TABLE.row().set(Items.NAME_PT, "x"))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining("not a column of champions");
      assertThatThrownBy(() -> writer.insert(Items.TABLE, List.of(ksante())))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining("A row of champions given for items");
      // A wrong value type behind an unchecked call.
      @SuppressWarnings({"unchecked", "rawtypes"})
      Column<Object> raw = (Column) Champions.ID;
      assertThatThrownBy(() -> Champions.TABLE.row().set(raw, "897"))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining("champions.id is INTEGER");
      // A definition that drifted from the schema.
      Table drifted = new Table("champions", Champions.ID, Champions.NAME);
      assertThatThrownBy(() -> writer.check(drifted))
          .isInstanceOf(IllegalStateException.class)
          .hasMessageContaining("does not match db/schema.sql");
      assertThatThrownBy(() -> writer.check(new Table("does_not_exist", Champions.ID)))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining("Unknown table");
    }
  }
}
