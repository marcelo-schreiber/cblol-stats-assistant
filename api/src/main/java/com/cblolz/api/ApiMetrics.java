package com.cblolz.api;

import com.cblolz.analyst.DailyBudget;
import java.time.Duration;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.LongAdder;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Counters of what happened to the questions (answered, refused by the rate limit, busy, heavy
 * queries, each kind of error) and the day's estimated LLM spending, written to the log as one
 * {@code API_STATS} line per interval when anything happened. Nothing about who asked: no IP, no
 * question. Not exposed over HTTP.
 */
final class ApiMetrics implements AutoCloseable {

  private static final Logger log = LoggerFactory.getLogger(ApiMetrics.class);

  static final Duration INTERVAL = Duration.ofMinutes(15);

  private final Map<String, LongAdder> counts = new ConcurrentHashMap<>();
  private final DailyBudget budget;
  private final ScheduledExecutorService timer;

  ApiMetrics(DailyBudget budget) {
    this(budget, true);
  }

  ApiMetrics(DailyBudget budget, boolean logPeriodically) {
    this.budget = budget;
    if (logPeriodically) {
      timer =
          Executors.newSingleThreadScheduledExecutor(
              Thread.ofPlatform().daemon().name("api-stats").factory());
      long every = INTERVAL.toSeconds();
      timer.scheduleAtFixedRate(this::logAndReset, every, every, TimeUnit.SECONDS);
    } else {
      timer = null;
    }
  }

  void count(String event) {
    counts.computeIfAbsent(event, k -> new LongAdder()).increment();
  }

  void count(String event, int times) {
    if (times > 0) {
      counts.computeIfAbsent(event, k -> new LongAdder()).add(times);
    }
  }

  /** The counts since the last call, sorted by name, and starts over. */
  Map<String, Long> drain() {
    Map<String, Long> drained = new TreeMap<>();
    counts.forEach((event, adder) -> {
      long value = adder.sumThenReset();
      if (value > 0) {
        drained.put(event, value);
      }
    });
    return drained;
  }

  /** The log line of an interval, or null when nothing happened. */
  String summary() {
    Map<String, Long> drained = drain();
    if (drained.isEmpty()) {
      return null;
    }
    return "API_STATS interval=%dm %s spent_today_usd=%s"
        .formatted(INTERVAL.toMinutes(), drained, budget.spentToday().toPlainString());
  }

  private void logAndReset() {
    try {
      String line = summary();
      if (line != null) {
        log.info(line);
      }
    } catch (RuntimeException e) {
      log.warn("Could not write the API stats: {}", e.toString());
    }
  }

  @Override
  public void close() {
    if (timer != null) {
      timer.shutdownNow();
      logAndReset();
    }
  }
}
