package com.cblolz.api;

import io.github.bucket4j.Bucket;
import io.github.bucket4j.ConsumptionProbe;
import io.github.bucket4j.TimeMeter;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Who may ask now, with Bucket4j token buckets in memory: per IP, {@code per-minute} and {@code
 * per-hour} questions and one at a time; a question whose SQL ran out of memory or time costs
 * {@code heavy-cost} more (it may have cost a new worker process). For all clients together, more
 * than {@code heavy-per-minute} heavy queries pause the API for {@code pause}: an attacker with
 * many IPs still cannot keep the single worker restarting (RT-010).
 */
final class RateLimiter {

  /** Why a question may not go ahead, and when to try again. */
  record Refusal(Reason reason, Duration retryAfter) {}

  enum Reason {
    /** The IP used its questions. */
    LIMIT,
    /** The IP already has a question running. */
    IN_FLIGHT,
    /** The API pauses after too many heavy queries. */
    PAUSED
  }

  private final ApiProperties limits;
  private final TimeMeter time;
  private final Map<String, Bucket> buckets;
  private final Set<String> inFlight = ConcurrentHashMap.newKeySet();
  private final Bucket heavy;
  private volatile long pausedUntilNanos = Long.MIN_VALUE;

  RateLimiter(ApiProperties limits) {
    this(limits, TimeMeter.SYSTEM_NANOTIME);
  }

  RateLimiter(ApiProperties limits, TimeMeter time) {
    this.limits = limits;
    this.time = time;
    this.buckets =
        new LinkedHashMap<>(256, 0.75f, true) {
          private static final long serialVersionUID = 1L;

          @Override
          protected boolean removeEldestEntry(Map.Entry<String, Bucket> eldest) {
            return size() > limits.maxTrackedIps();
          }
        };
    this.heavy =
        Bucket.builder()
            .withCustomTimePrecision(time)
            .addLimit(limit ->
                limit
                    .capacity(limits.heavyPerMinute())
                    .refillGreedy(limits.heavyPerMinute(), Duration.ofMinutes(1)))
            .build();
  }

  /**
   * Takes one question for this IP and marks it running; call {@link #finish} afterwards.
   *
   * @return null if the question may go ahead
   */
  Refusal start(String ip) {
    long now = time.currentTimeNanos();
    if (now < pausedUntilNanos) {
      return new Refusal(Reason.PAUSED, Duration.ofNanos(pausedUntilNanos - now));
    }
    if (!inFlight.add(ip)) {
      return new Refusal(Reason.IN_FLIGHT, Duration.ofSeconds(5));
    }
    ConsumptionProbe probe = bucket(ip).tryConsumeAndReturnRemaining(1);
    if (!probe.isConsumed()) {
      inFlight.remove(ip);
      return new Refusal(Reason.LIMIT, Duration.ofNanos(probe.getNanosToWaitForRefill()));
    }
    return null;
  }

  /** The question of this IP ended; heavy queries are charged to the IP and to everyone. */
  void finish(String ip, int heavyQueries) {
    inFlight.remove(ip);
    if (heavyQueries <= 0) {
      return;
    }
    bucket(ip).consumeIgnoringRateLimits((long) heavyQueries * limits.heavyCost());
    if (!heavy.tryConsume(heavyQueries)) {
      pausedUntilNanos = time.currentTimeNanos() + limits.pause().toNanos();
    }
  }

  int trackedIps() {
    synchronized (buckets) {
      return buckets.size();
    }
  }

  private Bucket bucket(String ip) {
    synchronized (buckets) {
      return buckets.computeIfAbsent(
          ip,
          key ->
              Bucket.builder()
                  .withCustomTimePrecision(time)
                  .addLimit(limit ->
                      limit
                          .capacity(limits.perMinute())
                          .refillGreedy(limits.perMinute(), Duration.ofMinutes(1)))
                  .addLimit(limit ->
                      limit
                          .capacity(limits.perHour())
                          .refillGreedy(limits.perHour(), Duration.ofHours(1)))
                  .build());
    }
  }
}
