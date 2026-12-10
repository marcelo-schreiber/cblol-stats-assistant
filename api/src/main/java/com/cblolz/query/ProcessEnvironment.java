package com.cblolz.query;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * What the operating system gives this process, logged once at startup: kernel, capabilities,
 * seccomp, no_new_privs, LSM label and class data archives. It tells which restrictions the host
 * (Render) really applies, so local tests can run with the same or looser ones and a sandbox for
 * the worker can be chosen from facts.
 */
final class ProcessEnvironment {

  private static final Set<String> STATUS_KEYS =
      Set.of("Uid", "CapEff", "CapBnd", "NoNewPrivs", "Seccomp", "Seccomp_filters");

  private ProcessEnvironment() {}

  static String describe() {
    List<String> parts = new ArrayList<>();
    parts.add("kernel=" + read(Path.of("/proc/sys/kernel/osrelease")));
    try {
      for (String line : Files.readAllLines(Path.of("/proc/self/status"))) {
        int colon = line.indexOf(':');
        if (colon > 0 && STATUS_KEYS.contains(line.substring(0, colon))) {
          parts.add(
              line.substring(0, colon) + "=" + line.substring(colon + 1).trim().split("\\s+")[0]);
        }
      }
    } catch (IOException | RuntimeException e) {
      parts.add("status=?");
    }
    parts.add("lsm=" + read(Path.of("/proc/self/attr/current")));
    parts.add("nonDumpable=" + ProcessCredentials.selfNonDumpable());
    parts.add("cds=" + classDataArchives());
    return String.join(" ", parts);
  }

  /**
   * The class data archives (CDS) this JVM mapped: the JDK's own and, in the image, the app's or
   * the worker's (the AOT cache, .aot, made at build time). The JVM skips an archive that does not
   * match it or the jars without failing, so the logs are where it shows that one is really used.
   * "none" if none, "?" outside Linux.
   */
  static String classDataArchives() {
    try (Stream<String> maps = Files.lines(Path.of("/proc/self/maps"))) {
      String archives =
          maps.map(line -> line.indexOf('/') < 0 ? "" : line.substring(line.indexOf('/')))
              .filter(path -> path.endsWith(".jsa") || path.endsWith(".aot"))
              .distinct()
              .sorted()
              .collect(Collectors.joining(","));
      return archives.isEmpty() ? "none" : archives;
    } catch (IOException | RuntimeException e) {
      return "?";
    }
  }

  private static String read(Path file) {
    try {
      String text = Files.readString(file).replace('\0', ' ').strip();
      return text.isEmpty() ? "none" : text.replace(' ', '_');
    } catch (IOException | RuntimeException e) {
      return "?";
    }
  }
}
