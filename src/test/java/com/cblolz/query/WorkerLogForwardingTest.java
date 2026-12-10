package com.cblolz.query;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

/**
 * RT-016: what a worker writes to stderr is not trusted. However much it writes, and with or
 * without line breaks, the app holds at most one capped line and logs a bounded amount per minute.
 */
class WorkerLogForwardingTest {

  private static InputStream text(String text) {
    return new ByteArrayInputStream(text.getBytes(StandardCharsets.UTF_8));
  }

  /** A stream of {@code size} bytes of 'a' with no line break, without holding it in memory. */
  private static InputStream endless(long size) {
    return new InputStream() {
      private long left = size;

      @Override
      public int read() {
        return left-- > 0 ? 'a' : -1;
      }
    };
  }

  private static List<String> forward(InputStream in, int maxLine, long budget, AtomicLong clock)
      throws IOException {
    List<String> lines = new ArrayList<>();
    WorkerProcess.forwardLines(in, maxLine, budget, clock::get, lines::add);
    return lines;
  }

  @Test
  void forwardsLinesAsTheyCome() throws IOException {
    assertThat(forward(text("INFO a\nWARN b\nlast"), 100, 1000, new AtomicLong()))
        .containsExactly("INFO a", "WARN b", "last");
    assertThat(forward(text(""), 100, 1000, new AtomicLong())).isEmpty();
  }

  @Test
  void aHugeLineIsCutWithoutHoldingIt() throws IOException {
    List<String> lines = forward(endless(300_000_000L), 8 * 1024, 1L << 20, new AtomicLong());

    assertThat(lines).hasSize(1);
    assertThat(lines.getFirst()).hasSize(8 * 1024 + 1).endsWith("a…");
  }

  @Test
  void pastTheBudgetLinesAreDroppedUntilTheNextMinute() throws IOException {
    AtomicLong clock = new AtomicLong();
    String flood = "0123456789\n".repeat(100);
    InputStream in =
        new InputStream() {
          private final InputStream first = text(flood);
          private final InputStream second = text("after\n");

          @Override
          public int read() throws IOException {
            int b = first.read();
            if (b != -1) {
              return b;
            }
            // The flood is over: a minute later, the worker logs again.
            clock.set(Duration.ofMinutes(1).toNanos());
            return second.read();
          }
        };

    List<String> lines = forward(in, 100, 55, clock);

    assertThat(lines).hasSize(7);
    assertThat(lines.subList(0, 5)).containsOnly("0123456789");
    assertThat(lines.get(5)).startsWith("WARN more than 55 bytes of log in a minute");
    assertThat(lines.get(6)).isEqualTo("after");
  }
}
