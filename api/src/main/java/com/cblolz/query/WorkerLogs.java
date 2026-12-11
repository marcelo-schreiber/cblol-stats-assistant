package com.cblolz.query;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Forwards a worker's stderr to the app's log, bounded whatever the worker writes: lines read as
 * bytes up to {@link #MAX_LOG_LINE_BYTES}, at most {@link #LOG_BYTES_PER_MINUTE} per minute, each
 * on one line with the worker's pid (RT-016, RT-017).
 */
final class WorkerLogs {

  private static final Logger log = LoggerFactory.getLogger(WorkerProcess.class);

  /** Bytes of a worker's log line the app keeps; the rest of the line is dropped (RT-016). */
  static final int MAX_LOG_LINE_BYTES = 8 * 1024;

  /** Bytes of a worker's log forwarded per minute; past it, lines are read and dropped (RT-016). */
  static final long LOG_BYTES_PER_MINUTE = 1L << 20;

  private static final long MINUTE_NANOS = Duration.ofMinutes(1).toNanos();

  private static final Pattern LOG_LEVEL =
      Pattern.compile("^(ERROR|WARN|INFO|DEBUG|TRACE)\\s+(.*)");

  private WorkerLogs() {}

  /** Forwards until the stream ends (the process exited). */
  static void forward(InputStream stderr, long pid) {
    try (InputStream err = new BufferedInputStream(stderr)) {
      forwardLines(
          err, MAX_LOG_LINE_BYTES, LOG_BYTES_PER_MINUTE, System::nanoTime, line -> log(line, pid));
    } catch (IOException e) {
      // The process ended.
    }
  }

  private static void log(String line, long pid) {
    Matcher matcher = LOG_LEVEL.matcher(line);
    String level = matcher.matches() ? matcher.group(1) : "INFO";
    String text =
        WorkerProtocol.oneLine(matcher.matches() ? matcher.group(2) : line, MAX_LOG_LINE_BYTES);
    switch (level) {
      case "ERROR" -> log.error("worker {}: {}", pid, text);
      case "WARN" -> log.warn("worker {}: {}", pid, text);
      case "DEBUG", "TRACE" -> log.debug("worker {}: {}", pid, text);
      default -> log.info("worker {}: {}", pid, text);
    }
  }

  /**
   * Reads lines from a worker's stderr in bytes, never holding more than {@code maxLine} of one (a
   * longer line is cut, marked with "…", and the rest of it skipped), and passes to {@code sink} at
   * most {@code budget} bytes per minute; past that, lines are read and dropped until the next
   * minute, with one warning. So whatever the worker writes, the app's memory and log stay bounded.
   */
  static void forwardLines(
      InputStream in, int maxLine, long budget, LongSupplier nanoTime, Consumer<String> sink)
      throws IOException {
    ByteArrayOutputStream line = new ByteArrayOutputStream(256);
    boolean cut = false;
    long windowStart = nanoTime.getAsLong();
    long used = 0;
    boolean dropping = false;
    while (true) {
      int b = in.read();
      if (b == -1 && line.size() == 0 && !cut) {
        return;
      }
      if (b == -1 || b == '\n') {
        long now = nanoTime.getAsLong();
        if (now - windowStart >= MINUTE_NANOS) {
          windowStart = now;
          used = 0;
          dropping = false;
        }
        used += line.size() + 1;
        if (used <= budget) {
          sink.accept(line.toString(StandardCharsets.UTF_8) + (cut ? "…" : ""));
        } else if (!dropping) {
          dropping = true;
          sink.accept(
              "WARN more than " + budget + " bytes of log in a minute: the rest of it is dropped");
        }
        line.reset();
        cut = false;
        if (b == -1) {
          return;
        }
      } else if (line.size() < maxLine) {
        line.write(b);
      } else {
        cut = true;
      }
    }
  }
}
