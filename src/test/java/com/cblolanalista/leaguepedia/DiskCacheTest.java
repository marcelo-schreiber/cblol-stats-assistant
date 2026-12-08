package com.cblolanalista.leaguepedia;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class DiskCacheTest {

  @TempDir Path root;

  @Test
  void roundTripsTextAndOverwrites() {
    DiskCache cache = new DiskCache(root);

    cache.put("page:V5 data:A", "first");
    cache.put("page:V5 data:A", "série 2 — ação");

    assertThat(cache.get("page:V5 data:A")).contains("série 2 — ação");
    assertThat(cache.get("page:other")).isEmpty();
  }

  @Test
  void corruptEntriesAreTreatedAsMisses() throws Exception {
    DiskCache cache = new DiskCache(root);
    Path file = cache.pathFor("key");
    Files.createDirectories(file.getParent());
    Files.writeString(file, "not gzip");

    assertThat(cache.get("key")).isEmpty();
  }
}
