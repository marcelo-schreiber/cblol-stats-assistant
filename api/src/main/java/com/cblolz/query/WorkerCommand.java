package com.cblolz.query;

import java.io.File;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.jar.JarFile;
import java.util.stream.Collectors;

/**
 * How a worker process is started: the operating-system limits ({@code ulimit} in {@code /bin/sh}),
 * the seccomp launcher when configured, and the JVM with its options and class path. Only builds
 * the command line; {@link WorkerProcess} runs it.
 */
final class WorkerCommand {

  private static final String BOOT_LAUNCHER =
      "org.springframework.boot.loader.launch.PropertiesLauncher";

  /** Default stack of native threads DuckDB starts (24 of them): 8 MB each would count 192 MB. */
  static final int NATIVE_STACK_KB = 256;

  private WorkerCommand() {}

  /**
   * The worker's command line: {@code /bin/sh} sets the limits with {@code ulimit} and then runs
   * the JVM in its place ({@code exec}), so the limits apply to the JVM and DuckDB inside it. If
   * {@code ulimit} fails, nothing starts.
   */
  static List<String> of(QueryProperties properties, String classpath) {
    List<String> java = new ArrayList<>();
    java.add(Path.of(System.getProperty("java.home"), "bin", "java").toString());
    java.addAll(
        List.of(
            "-Xmx" + properties.worker().heap().toMegabytes() + "m",
            "-XX:+UseSerialGC",
            "-XX:TieredStopAtLevel=1",
            "-XX:ReservedCodeCacheSize=32m",
            "-XX:MaxMetaspaceSize=64m",
            "-XX:+ExitOnOutOfMemoryError",
            // A crash from the memory cap is expected: no hs_err file, no core dump, no stdout.
            "-XX:ErrorFile=/dev/null",
            "-XX:-CreateCoredumpOnCrash",
            "-XX:+DisplayVMOutputToStderr",
            "-XX:-UsePerfData",
            "-Dfile.encoding=UTF-8",
            "-Dlogback.configurationFile=logback-worker.xml",
            "--enable-native-access=ALL-UNNAMED"));
    java.addAll(properties.worker().jvmOptions());
    // The JVM's own messages (unified logging) go to stdout by default, which is the protocol: a
    // warning there, such as a class data archive that does not match, would break it. After the
    // extra options, so none of them can turn that back on.
    java.addAll(List.of("-Xlog:disable", "-Xlog:all=warning:stderr"));
    // The worker runs in the temp directory: every class path entry must be absolute.
    classpath =
        Arrays.stream(classpath.split(File.pathSeparator))
            .map(entry -> Path.of(entry).toAbsolutePath().toString())
            .collect(Collectors.joining(File.pathSeparator));
    if (isBootJar(classpath)) {
      // java -jar cblolz.jar: the classes are nested in the jar; Boot's launcher finds them.
      java.add("-Dloader.main=" + QueryWorker.class.getName());
      java.addAll(List.of("-cp", classpath, BOOT_LAUNCHER));
    } else {
      java.addAll(List.of("-cp", classpath, QueryWorker.class.getName()));
    }
    List<String> command = new ArrayList<>();
    command.addAll(
        List.of(
            "/bin/sh",
            "-c",
            // The app's stdout pipe becomes descriptor 3, the protocol; the worker's stdout goes
            // to stderr with the logs, so the JVM cannot write on the protocol (RT-018).
            "ulimit -d \"$1\" && ulimit -s \"$2\" && shift 2 && exec \"$@\" 3>&1 1>&2",
            "cblolz-query-worker",
            String.valueOf(properties.worker().memoryLimit().toKilobytes()),
            String.valueOf(NATIVE_STACK_KB)));
    Path sandbox = properties.worker().sandbox();
    if (sandbox != null) {
      // The launcher loads a seccomp filter and then runs the JVM in its place (same pid).
      command.addAll(List.of(sandbox.toString(), "--"));
    }
    command.addAll(java);
    return command;
  }

  private static boolean isBootJar(String classpath) {
    if (classpath.contains(File.pathSeparator) || !classpath.endsWith(".jar")) {
      return false;
    }
    try (JarFile jar = new JarFile(classpath)) {
      return jar.getManifest() != null
          && jar.getManifest().getMainAttributes().getValue("Spring-Boot-Classes") != null;
    } catch (IOException e) {
      return false;
    }
  }
}
