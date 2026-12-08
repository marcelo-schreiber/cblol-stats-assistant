package com.cblolz;

import com.cblolz.transform.TransformProperties;
import com.cblolz.transform.Transformer;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/** cblolz.duckdb built from the test fixture (one real game), once per test JVM. */
public final class TestDatabase {

  public static final Path FIXTURE = Path.of("src/test/resources/fixtures/raw-mini");

  private static Path database;

  private TestDatabase() {}

  public static synchronized Path fixture() {
    if (database == null) {
      try {
        Path dir = Files.createTempDirectory("cblolz-test-db");
        Path file = dir.resolve("cblolz.duckdb");
        new Transformer(
                new ObjectMapper(), new TransformProperties(FIXTURE, file, "LTA South", List.of()))
            .run();
        database = file;
      } catch (IOException e) {
        throw new UncheckedIOException(e);
      }
    }
    return database;
  }
}
