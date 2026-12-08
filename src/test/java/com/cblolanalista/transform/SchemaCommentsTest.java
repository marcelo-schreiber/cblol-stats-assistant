package com.cblolanalista.transform;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Quality gate: every table, view and column carries a COMMENT, because the comments are what the
 * LLM reads to write SQL.
 */
class SchemaCommentsTest {

  @TempDir Path dir;

  @Test
  void everyTableViewAndColumnHasAComment() throws Exception {
    Path db = dir.resolve("schema.duckdb");
    try (DuckDbWriter writer = new DuckDbWriter(db.toString(), new ObjectMapper())) {
      writer.runScript("/db/schema.sql");
    }

    List<List<String>> uncommented =
        TransformerTest.query(
            db,
            "SELECT 'table ' || table_name FROM duckdb_tables()"
                + " WHERE NOT internal AND coalesce(trim(comment), '') = ''"
                + " UNION ALL SELECT 'view ' || view_name FROM duckdb_views()"
                + " WHERE NOT internal AND coalesce(trim(comment), '') = ''"
                + " UNION ALL SELECT 'column ' || table_name || '.' || column_name FROM duckdb_columns()"
                + " WHERE NOT internal AND coalesce(trim(comment), '') = ''");

    assertThat(uncommented).as("objects without COMMENT").isEmpty();
    assertThat(
            TransformerTest.query(db, "SELECT count(*) FROM duckdb_columns() WHERE NOT internal"))
        .as("sanity: the schema has columns")
        .isNotEqualTo(List.of(List.of("0")));
  }
}
