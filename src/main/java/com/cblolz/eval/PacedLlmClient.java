package com.cblolz.eval;

import com.cblolz.analyst.AnalystException;
import com.cblolz.analyst.AnalystException.Kind;
import com.cblolz.analyst.LlmClient;
import com.cblolz.analyst.LlmReply;
import java.time.Duration;
import java.util.List;
import java.util.function.LongSupplier;

/**
 * Spaces the LLM calls of an eval run so they stay under the provider's per-account request limit
 * (50 per minute at EmpirioLabs): fast models answer a question in ~1.5 s with 2 calls, which would
 * pass it and turn questions into HTTP 429 errors. One {@link Pacer} is shared by every model of
 * the run.
 */
final class PacedLlmClient implements LlmClient {

  private final LlmClient delegate;
  private final Pacer pacer;

  PacedLlmClient(LlmClient delegate, Pacer pacer) {
    this.delegate = delegate;
    this.pacer = pacer;
  }

  @Override
  public LlmReply complete(List<Message> messages, Mode mode) {
    pacer.await();
    return delegate.complete(messages, mode);
  }

  /** Blocks the calling thread; abstracted so tests do not really wait. */
  @FunctionalInterface
  interface Sleeper {
    void sleep(long nanos) throws InterruptedException;
  }

  /** Lets one call start per interval. */
  static final class Pacer {

    private final long intervalNanos;
    private final LongSupplier nanoTime;
    private final Sleeper sleeper;
    private long next = Long.MIN_VALUE;

    Pacer(Duration interval) {
      this(interval, System::nanoTime, nanos -> Thread.sleep(Duration.ofNanos(nanos)));
    }

    Pacer(Duration interval, LongSupplier nanoTime, Sleeper sleeper) {
      this.intervalNanos = interval.toNanos();
      this.nanoTime = nanoTime;
      this.sleeper = sleeper;
    }

    synchronized void await() {
      long now = nanoTime.getAsLong();
      if (next != Long.MIN_VALUE && now < next) {
        try {
          sleeper.sleep(next - now);
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
          throw new AnalystException(Kind.TIMEOUT, "Interrupted while pacing LLM calls");
        }
        now = next;
      }
      next = now + intervalNanos;
    }
  }
}
