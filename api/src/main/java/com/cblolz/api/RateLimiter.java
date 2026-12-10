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
 * Who may ask now, in memory: per IP, {@code per-minute} and {@code per-hour} questions (Bucket4j
 * token buckets) and one at a time. A question whose SQL ran out of memory or time (it may have
 * cost a new worker process, ~13 s on Render: RT-010) puts its IP in backoff: {@code
 * heavy-backoff}, doubled at each new heavy question, up to {@code heavy-backoff-max}. When more
 * than {@code heavy-per-minute} heavy questions come from everyone together (an attack from many
 * IPs), the next one gets the longest backoff straight away. Nobody else is refused: the API never
 * pauses for all.
 */
final class RateLimiter {

  /** Why a question may not go ahead, and when to try again. */
  record Refusal(Reason reason, Duration retryAfter) {}

  enum Reason {
    /** The IP used its questions. */
    LIMIT,
    /** The IP already has a question running. */
    IN_FLIGHT,
    /** A recent question of the IP ran out of memory or time. */
    BACKOFF
  }

  /** What is known of one IP. Guarded by the map's lock. */
  private static final class Client {
    final Bucket questions;
    int strikes;
    long lastStrikeNanos;
    long blockedUntilNanos = Long.MIN_VALUE;

    Client(Bucket questions) {
      this.questions = questions;
    }
  }

  private final ApiProperties limits;
  private final TimeMeter time;
  private final Map<String, Client> clients;
  private final Set<String> inFlight = ConcurrentHashMap.newKeySet();
  private final Bucket heavy;

  RateLimiter(ApiProperties limits) {
    this(limits, TimeMeter.SYSTEM_NANOTIME);
  }

  RateLimiter(ApiProperties limits, TimeMeter time) {
    this.limits = limits;
    this.time = time;
    this.clients =
        new LinkedHashMap<>(256, 0.75f, true) {
          private static final long serialVersionUID = 1L;

          @Override
          protected boolean removeEldestEntry(Map.Entry<String, Client> eldest) {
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
    synchronized (clients) {
      Client client = client(ip);
      if (now < client.blockedUntilNanos) {
        return new Refusal(Reason.BACKOFF, Duration.ofNanos(client.blockedUntilNanos - now));
      }
      if (!inFlight.add(ip)) {
        return new Refusal(Reason.IN_FLIGHT, Duration.ofSeconds(5));
      }
      ConsumptionProbe probe = client.questions.tryConsumeAndReturnRemaining(1);
      if (!probe.isConsumed()) {
        inFlight.remove(ip);
        return new Refusal(Reason.LIMIT, Duration.ofNanos(probe.getNanosToWaitForRefill()));
      }
      return null;
    }
  }

  /**
   * The question of this IP ended; if any of its SQL ran out of memory or time, the IP waits.
   *
   * @return how long the IP waits now (zero if it does not)
   */
  Duration finish(String ip, int heavyQueries) {
    inFlight.remove(ip);
    if (heavyQueries <= 0) {
      return Duration.ZERO;
    }
    long now = time.currentTimeNanos();
    boolean underAttack = !heavy.tryConsume(1);
    synchronized (clients) {
      Client client = client(ip);
      // Strikes are forgotten after a quiet heavy-backoff-max.
      if (client.strikes > 0 && now - client.lastStrikeNanos > limits.heavyBackoffMax().toNanos()) {
        client.strikes = 0;
      }
      client.strikes++;
      client.lastStrikeNanos = now;
      Duration backoff = underAttack ? limits.heavyBackoffMax() : backoff(client.strikes);
      client.blockedUntilNanos = now + backoff.toNanos();
      return backoff;
    }
  }

  /** heavy-backoff × 2^(strikes - 1), at most heavy-backoff-max. */
  private Duration backoff(int strikes) {
    Duration max = limits.heavyBackoffMax();
    Duration backoff = limits.heavyBackoff();
    for (int i = 1; i < strikes && backoff.compareTo(max) < 0; i++) {
      backoff = backoff.multipliedBy(2);
    }
    return backoff.compareTo(max) < 0 ? backoff : max;
  }

  int trackedIps() {
    synchronized (clients) {
      return clients.size();
    }
  }

  private Client client(String ip) {
    return clients.computeIfAbsent(
        ip,
        key ->
            new Client(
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
                    .build()));
  }
}
