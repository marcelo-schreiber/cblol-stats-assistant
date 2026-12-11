package com.cblolz.api;

import io.github.bucket4j.Bucket;
import io.github.bucket4j.ConsumptionProbe;
import io.github.bucket4j.TimeMeter;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Who may ask now, in memory, per client ({@link ClientIp#of}: an IPv4 address or an IPv6 /64):
 * {@code per-minute} and {@code per-hour} questions (Bucket4j token buckets), one at a time, and at
 * most {@code per-ip-daily-usd} of LLM spending per UTC day, so a handful of clients cannot spend
 * the whole daily cap for everyone. A question whose SQL ran out of memory or time (it may have
 * cost a new worker process, ~13 s on Render: RT-010) puts its client in backoff: {@code
 * heavy-backoff}, doubled at each new heavy question, up to {@code heavy-backoff-max}. When more
 * than {@code heavy-per-minute} heavy questions come from everyone together (an attack from many
 * IPs), the next one gets the longest backoff straight away. Nobody else is refused: the API never
 * pauses for all.
 *
 * <p>At most {@code max-tracked-ips} clients are kept. Past it the least recently seen client that
 * is not held back (in backoff, out of its daily share or with a question running) is forgotten, so
 * flooding the table with new addresses does not erase a penalty.
 */
final class RateLimiter {

  /** Why a question may not go ahead, and when to try again. */
  record Refusal(Reason reason, Duration retryAfter) {}

  enum Reason {
    /** The client used its questions. */
    LIMIT,
    /** The client already has a question running. */
    IN_FLIGHT,
    /** A recent question of the client ran out of memory or time. */
    BACKOFF,
    /** The client spent its share of today's LLM budget. */
    SPENT
  }

  /** What is known of one client. Guarded by the map's lock. */
  private static final class Client {
    final Bucket questions;
    int strikes;
    long lastStrikeNanos;
    long blockedUntilNanos = Long.MIN_VALUE;
    LocalDate spendDay;
    BigDecimal spentUsd = BigDecimal.ZERO;

    Client(Bucket questions) {
      this.questions = questions;
    }
  }

  private final ApiProperties limits;
  private final TimeMeter time;
  private final Clock clock;
  private final LinkedHashMap<String, Client> clients = new LinkedHashMap<>(256, 0.75f, true);
  private final Set<String> inFlight = ConcurrentHashMap.newKeySet();
  private final Bucket heavy;

  RateLimiter(ApiProperties limits) {
    this(limits, TimeMeter.SYSTEM_NANOTIME, Clock.systemUTC());
  }

  /**
   * @param time for the buckets and backoffs
   * @param clock for the UTC day of the spending shares
   */
  RateLimiter(ApiProperties limits, TimeMeter time, Clock clock) {
    this.limits = limits;
    this.time = time;
    this.clock = clock;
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
   * Takes one question for this client and marks it running; call {@link #finish} afterwards.
   *
   * @return null if the question may go ahead
   */
  Refusal start(String ip) {
    long now = time.currentTimeNanos();
    LocalDate today = today();
    synchronized (clients) {
      Client client = client(ip, now, today);
      if (now < client.blockedUntilNanos) {
        return new Refusal(Reason.BACKOFF, Duration.ofNanos(client.blockedUntilNanos - now));
      }
      if (outOfShare(client, today)) {
        return new Refusal(Reason.SPENT, untilTomorrow());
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
   * The question of this client ended: counts what it spent, and if any of its SQL ran out of
   * memory or time, the client waits.
   *
   * @param costUsd what the question's LLM calls cost (failed ones included)
   * @return how long the client waits now because of heavy queries (zero if it does not)
   */
  Duration finish(String ip, int heavyQueries, BigDecimal costUsd) {
    long now = time.currentTimeNanos();
    LocalDate today = today();
    boolean underAttack = heavyQueries > 0 && !heavy.tryConsume(1);
    synchronized (clients) {
      inFlight.remove(ip);
      Client client = client(ip, now, today);
      if (costUsd != null && costUsd.signum() > 0) {
        roll(client, today);
        client.spentUsd = client.spentUsd.add(costUsd);
      }
      if (heavyQueries <= 0) {
        return Duration.ZERO;
      }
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

  private LocalDate today() {
    return LocalDate.now(clock.withZone(ZoneOffset.UTC));
  }

  private Duration untilTomorrow() {
    Instant now = clock.instant();
    Instant midnight = today().plusDays(1).atStartOfDay(ZoneOffset.UTC).toInstant();
    return Duration.between(now, midnight);
  }

  private static void roll(Client client, LocalDate today) {
    if (!today.equals(client.spendDay)) {
      client.spendDay = today;
      client.spentUsd = BigDecimal.ZERO;
    }
  }

  private boolean outOfShare(Client client, LocalDate today) {
    roll(client, today);
    return client.spentUsd.compareTo(limits.perIpDailyUsd()) >= 0;
  }

  /** Whether forgetting this client would lift something that holds it back. */
  private boolean heldBack(String ip, Client client, long now, LocalDate today) {
    return now < client.blockedUntilNanos || outOfShare(client, today) || inFlight.contains(ip);
  }

  private Client client(String ip, long now, LocalDate today) {
    Client client = clients.get(ip);
    if (client != null) {
      return client;
    }
    if (clients.size() >= limits.maxTrackedIps()) {
      forgetOne(now, today);
    }
    client =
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
                .build());
    clients.put(ip, client);
    return client;
  }

  /**
   * Forgets the least recently seen client that is not held back; if every client is held back, the
   * least recently seen one (the table must stay bounded; penalties expire within the hour).
   */
  private void forgetOne(long now, LocalDate today) {
    Iterator<Map.Entry<String, Client>> entries = clients.entrySet().iterator();
    while (entries.hasNext()) {
      Map.Entry<String, Client> entry = entries.next();
      if (!heldBack(entry.getKey(), entry.getValue(), now, today)) {
        entries.remove();
        return;
      }
    }
    Iterator<String> eldest = clients.keySet().iterator();
    if (eldest.hasNext()) {
      eldest.next();
      eldest.remove();
    }
  }
}
