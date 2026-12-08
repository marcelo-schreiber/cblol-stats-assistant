package com.cblolz.transform;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * scripts/package-data.sh and scripts/fetch-data.sh round trip: what is packaged for a GitHub
 * Release comes back byte for byte, the checksums are verified, and packaging is reproducible. The
 * "release" is a local directory served through a file:// URL, so there is no network.
 */
class ReleaseScriptsTest {

  @TempDir Path dir;

  @Test
  void packagedDataComesBackIdenticalAndPackagingIsReproducible() throws Exception {
    assumeTrue(
        available("bash") && available("zstd") && available("curl"), "needs bash, zstd, curl");
    Path raw = dir.resolve("raw/lta-mini");
    copy(TransformerTest.FIXTURE, raw);
    Path db = dir.resolve("data/cblolz.duckdb");
    TransformerTest.transform(raw, db);
    Path release = dir.resolve("releases/data-test");

    run(
        Map.of("RAW_DIR", raw.toString(), "DB", db.toString(), "OUT", release.toString()),
        "scripts/package-data.sh");
    Path again = dir.resolve("again");
    run(
        Map.of("RAW_DIR", raw.toString(), "DB", db.toString(), "OUT", again.toString()),
        "scripts/package-data.sh");
    Path fetched = dir.resolve("fetched");
    run(
        Map.of("BASE_URL", dir.resolve("releases").toUri().toString(), "DEST", fetched.toString()),
        "scripts/fetch-data.sh",
        "data-test");

    assertThat(Files.readString(release.resolve("SHA256SUMS")))
        .contains("raw-lta-mini.tar.zst", "cblolz.duckdb.zst")
        .isEqualTo(Files.readString(again.resolve("SHA256SUMS")));
    assertSameFiles(fetched.resolve("raw/lta-mini"), raw);
    assertThat(Files.mismatch(fetched.resolve("data/cblolz.duckdb"), db)).isEqualTo(-1L);
  }

  @Test
  void fetchRefusesAFileThatDoesNotMatchItsChecksum() throws Exception {
    assumeTrue(
        available("bash") && available("zstd") && available("curl"), "needs bash, zstd, curl");
    Path release = dir.resolve("releases/data-test");
    Files.createDirectories(release);
    Files.writeString(release.resolve("cblolz.duckdb.zst"), "not what was published");
    Files.writeString(release.resolve("SHA256SUMS"), "0".repeat(64) + "  cblolz.duckdb.zst\n");

    Process process =
        start(
            Map.of(
                "BASE_URL", dir.resolve("releases").toUri().toString(),
                "DEST", dir.resolve("fetched").toString()),
            "scripts/fetch-data.sh",
            "data-test");

    assertThat(process.waitFor()).isNotZero();
    assertThat(dir.resolve("fetched/data/cblolz.duckdb")).doesNotExist();
  }

  private static void run(Map<String, String> env, String... command) throws Exception {
    Process process = start(env, command);
    String output = new String(process.getInputStream().readAllBytes());
    assertThat(process.waitFor()).as(String.join(" ", command) + "\n" + output).isZero();
  }

  private static Process start(Map<String, String> env, String... command) throws IOException {
    ProcessBuilder builder =
        new ProcessBuilder(Stream.concat(Stream.of("bash"), Stream.of(command)).toList())
            .redirectErrorStream(true);
    builder.environment().putAll(env);
    return builder.start();
  }

  private static boolean available(String tool) {
    try {
      return new ProcessBuilder("bash", "-c", "command -v " + tool).start().waitFor() == 0;
    } catch (IOException | InterruptedException e) {
      return false;
    }
  }

  private static void copy(Path from, Path to) throws IOException {
    try (Stream<Path> files = Files.walk(from)) {
      for (Path source : files.toList()) {
        Path target = to.resolve(from.relativize(source).toString());
        if (Files.isDirectory(source)) {
          Files.createDirectories(target);
        } else {
          Files.copy(source, target);
        }
      }
    }
  }

  private static void assertSameFiles(Path actual, Path expected) throws IOException {
    assertThat(relativeFiles(actual)).isEqualTo(relativeFiles(expected));
    for (Path file : relativeFiles(expected)) {
      assertThat(Files.mismatch(actual.resolve(file), expected.resolve(file)))
          .as(file.toString())
          .isEqualTo(-1L);
    }
  }

  private static java.util.List<Path> relativeFiles(Path root) throws IOException {
    try (Stream<Path> walk = Files.walk(root)) {
      return walk.filter(Files::isRegularFile).map(root::relativize).sorted().toList();
    }
  }
}
