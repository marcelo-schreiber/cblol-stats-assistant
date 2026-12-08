package com.cblolanalista.transform;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import java.util.zip.GZIPInputStream;

/** Read access to a raw snapshot written by {@code RawIngestor}. */
final class RawSnapshot {

  /** Orders Data Dragon versions numerically: 15.2.1 before 15.10.1. */
  static final Comparator<String> VERSION_ORDER =
      (a, b) -> {
        String[] x = a.split("\\.");
        String[] y = b.split("\\.");
        for (int i = 0; i < Math.min(x.length, y.length); i++) {
          int cmp = Integer.compare(Integer.parseInt(x[i]), Integer.parseInt(y[i]));
          if (cmp != 0) {
            return cmp;
          }
        }
        return Integer.compare(x.length, y.length);
      };

  private final Path root;
  private final ObjectMapper json;

  RawSnapshot(Path root, ObjectMapper json) {
    this.root = root;
    this.json = json;
  }

  List<Map<String, String>> cargo(String table) {
    try {
      return json.readValue(
          root.resolve("cargo").resolve(table + ".json").toFile(), new TypeReference<>() {});
    } catch (IOException e) {
      throw new UncheckedIOException("Missing or unreadable cargo table " + table, e);
    }
  }

  JsonNode game(String id) {
    return gzipJson(root.resolve("games").resolve(id + ".json.gz"));
  }

  JsonNode timeline(String id) {
    return gzipJson(root.resolve("timelines").resolve(id + ".json.gz"));
  }

  /** Data Dragon versions present in the snapshot, oldest first. */
  List<String> ddragonVersions() {
    Path dir = root.resolve("ddragon");
    try (Stream<Path> entries = Files.list(dir)) {
      return entries
          .filter(Files::isDirectory)
          .map(p -> p.getFileName().toString())
          .sorted(VERSION_ORDER)
          .toList();
    } catch (IOException e) {
      throw new UncheckedIOException("Missing Data Dragon directory " + dir, e);
    }
  }

  JsonNode ddragon(String version, String language, String file) {
    Path path = root.resolve("ddragon").resolve(version).resolve(language).resolve(file);
    try {
      return json.readTree(path.toFile());
    } catch (IOException e) {
      throw new UncheckedIOException("Missing or unreadable " + path, e);
    }
  }

  private JsonNode gzipJson(Path path) {
    try (InputStream raw = Files.newInputStream(path);
        InputStream in = new GZIPInputStream(raw)) {
      return json.readTree(in);
    } catch (IOException e) {
      throw new UncheckedIOException("Missing or unreadable " + path, e);
    }
  }
}
