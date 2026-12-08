package com.cblolanalista.leaguepedia;

import static java.nio.charset.StandardCharsets.UTF_8;
import static java.nio.file.StandardCopyOption.ATOMIC_MOVE;
import static java.nio.file.StandardCopyOption.REPLACE_EXISTING;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Optional;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Gzipped text cache on disk, one file per key ({@code <root>/ab/abcd....json.gz}, named by the
 * key's SHA-256). Writes are atomic, so an interrupted run never leaves a half-written entry.
 */
public final class DiskCache {

  private static final Logger log = LoggerFactory.getLogger(DiskCache.class);

  private final Path root;

  public DiskCache(Path root) {
    this.root = root;
  }

  public Optional<String> get(String key) {
    Path file = pathFor(key);
    if (!Files.isRegularFile(file)) {
      return Optional.empty();
    }
    try (InputStream raw = Files.newInputStream(file);
        InputStream in = new GZIPInputStream(raw)) {
      return Optional.of(new String(in.readAllBytes(), UTF_8));
    } catch (IOException e) {
      log.warn("Ignoring unreadable cache entry {}: {}", file, e.toString());
      return Optional.empty();
    }
  }

  public void put(String key, String value) {
    Path file = pathFor(key);
    try {
      Files.createDirectories(file.getParent());
      Path tmp = Files.createTempFile(file.getParent(), file.getFileName().toString(), ".tmp");
      try (OutputStream raw = Files.newOutputStream(tmp);
          OutputStream out = new GZIPOutputStream(raw)) {
        out.write(value.getBytes(UTF_8));
      }
      Files.move(tmp, file, REPLACE_EXISTING, ATOMIC_MOVE);
    } catch (IOException e) {
      throw new UncheckedIOException("Could not write cache entry " + file, e);
    }
  }

  Path pathFor(String key) {
    String hash = sha256(key);
    return root.resolve(hash.substring(0, 2)).resolve(hash + ".json.gz");
  }

  private static String sha256(String text) {
    try {
      return HexFormat.of()
          .formatHex(MessageDigest.getInstance("SHA-256").digest(text.getBytes(UTF_8)));
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("SHA-256 is always available", e);
    }
  }
}
