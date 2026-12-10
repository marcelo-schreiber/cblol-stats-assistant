package com.cblolz.query;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/**
 * Who a process is, from {@code /proc/<pid>/status} (Linux): the worker reports its own on the
 * ready line (logged), and the app checks it is non-dumpable before starting a worker.
 *
 * @param uid the user id, or -1 if unknown or if the real, effective, saved and file-system ids
 *     differ (such a process could switch back to another of them)
 * @param privileged whether the process holds any capability (permitted, effective or ambient)
 * @param noNewPrivs whether no program it runs can gain privileges (setuid bits, file capabilities)
 * @param seccompFilter whether a seccomp filter limits the syscalls it may make (mode 2)
 */
record ProcessCredentials(long uid, boolean privileged, boolean noNewPrivs, boolean seccompFilter) {

  static final ProcessCredentials UNKNOWN = new ProcessCredentials(-1, false, false, false);

  /** This process, or {@link #UNKNOWN} outside Linux. */
  static ProcessCredentials self() {
    try {
      return parse(Files.readAllLines(Path.of("/proc/self/status")));
    } catch (IOException | RuntimeException e) {
      return UNKNOWN;
    }
  }

  static ProcessCredentials parse(List<String> status) {
    long uid = -1;
    boolean privileged = false;
    boolean noNewPrivs = false;
    boolean seccompFilter = false;
    for (String line : status) {
      int colon = line.indexOf(':');
      if (colon < 0) {
        continue;
      }
      String key = line.substring(0, colon);
      String[] values = line.substring(colon + 1).trim().split("\\s+");
      switch (key) {
        case "Uid" -> uid = sameId(values);
        case "CapPrm", "CapEff", "CapAmb" -> privileged |= !values[0].matches("0+");
        case "NoNewPrivs" -> noNewPrivs = values[0].equals("1");
        case "Seccomp" -> seccompFilter = values[0].equals("2");
        default -> {
          // Not needed.
        }
      }
    }
    return new ProcessCredentials(uid, privileged, noNewPrivs, seccompFilter);
  }

  private static long sameId(String[] ids) {
    if (ids.length == 0 || !ids[0].matches("\\d+")) {
      return -1;
    }
    for (String id : ids) {
      if (!id.equals(ids[0])) {
        return -1;
      }
    }
    return Long.parseLong(ids[0]);
  }

  /**
   * Whether this process is non-dumpable: then no other process of its user, without
   * CAP_SYS_PTRACE, can open its {@code /proc} entries (environment, memory, maps), and the kernel
   * makes them root's. Linux does that to a process that runs a program it may not read (the image
   * makes the java binary execute-only). False when unknown, or when running as root.
   */
  static boolean selfNonDumpable() {
    try {
      Object owner = Files.getAttribute(Path.of("/proc/self/environ"), "unix:uid");
      long uid = self().uid();
      return uid > 0 && owner instanceof Integer id && id == 0;
    } catch (IOException | RuntimeException e) {
      return false;
    }
  }
}
