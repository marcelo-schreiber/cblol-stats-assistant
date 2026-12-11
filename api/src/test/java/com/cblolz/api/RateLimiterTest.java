package com.cblolz.api;

import static org.assertj.core.api.Assertions.assertThat;

import com.cblolz.api.ApiProperties.ClientIpSource;
import com.cblolz.api.RateLimiter.Reason;
import io.github.bucket4j.TimeMeter;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import org.junit.jupiter.api.Test;

class RateLimiterTest {

  /** A clock the test moves. */
  private static final class FakeTime implements TimeMeter {
    long nanos = 1_000_000_000L;

    @Override
    public long currentTimeNanos() {
      return nanos;
    }

    @Override
    public boolean isWallClockBased() {
      return false;
    }

    void advance(Duration duration) {
      nanos += duration.toNanos();
    }
  }

  /** A wall clock for the UTC day of the spending shares. */
  private static final class MovableClock extends Clock {
    Instant now = Instant.parse("2026-12-10T20:00:00Z");

    @Override
    public ZoneId getZone() {
      return ZoneOffset.UTC;
    }

    @Override
    public Clock withZone(ZoneId zone) {
      return this;
    }

    @Override
    public Instant instant() {
      return now;
    }
  }

  private final FakeTime time = new FakeTime();
  private final MovableClock clock = new MovableClock();

  private RateLimiter limiter(int perMinute, int perHour, int maxIps) {
    return new RateLimiter(
        new ApiProperties(
            ClientIpSource.REMOTE_ADDR,
            perMinute,
            perHour,
            new BigDecimal("0.01"),
            Duration.ofMinutes(1),
            Duration.ofHours(1),
            maxIps,
            6,
            4096,
            2,
            Duration.ofMillis(200)),
        time,
        clock);
  }

  private static void ask(RateLimiter limiter, String ip, int heavy) {
    assertThat(limiter.start(ip)).as("question of " + ip).isNull();
    limiter.finish(ip, heavy, BigDecimal.ZERO);
  }

  @Test
  void eachIpHasItsQuestionsPerMinute() {
    RateLimiter limiter = limiter(3, 30, 100);
    for (int i = 0; i < 3; i++) {
      ask(limiter, "a", 0);
    }

    RateLimiter.Refusal refusal = limiter.start("a");
    assertThat(refusal.reason()).isEqualTo(Reason.LIMIT);
    assertThat(refusal.retryAfter()).isPositive().isLessThanOrEqualTo(Duration.ofSeconds(20));
    // Another IP is not affected.
    ask(limiter, "b", 0);
    // Refilled over the minute: one question every 20 s.
    time.advance(Duration.ofSeconds(20));
    ask(limiter, "a", 0);
  }

  @Test
  void andItsQuestionsPerHour() {
    RateLimiter limiter = limiter(5, 6, 100);
    for (int i = 0; i < 6; i++) {
      ask(limiter, "a", 0);
      time.advance(Duration.ofSeconds(15));
    }

    RateLimiter.Refusal refusal = limiter.start("a");
    assertThat(refusal.reason()).isEqualTo(Reason.LIMIT);
    assertThat(refusal.retryAfter()).isGreaterThan(Duration.ofMinutes(5));
  }

  @Test
  void oneQuestionAtATimePerIp() {
    RateLimiter limiter = limiter(5, 30, 100);
    assertThat(limiter.start("a")).isNull();

    assertThat(limiter.start("a").reason()).isEqualTo(Reason.IN_FLIGHT);
    limiter.finish("a", 0, BigDecimal.ZERO);
    assertThat(limiter.start("a")).isNull();
  }

  @Test
  void aHeavyQuestionPutsOnlyItsIpInABackoffThatDoubles() {
    RateLimiter limiter = limiter(5, 30, 100);
    assertThat(limiter.start("a")).isNull();
    assertThat(limiter.finish("a", 1, BigDecimal.ZERO)).isEqualTo(Duration.ofMinutes(1));

    RateLimiter.Refusal refusal = limiter.start("a");
    assertThat(refusal.reason()).isEqualTo(Reason.BACKOFF);
    assertThat(refusal.retryAfter()).isEqualTo(Duration.ofMinutes(1));
    // Nobody else waits.
    ask(limiter, "b", 0);

    time.advance(Duration.ofMinutes(1));
    assertThat(limiter.start("a")).isNull();
    assertThat(limiter.finish("a", 1, BigDecimal.ZERO)).isEqualTo(Duration.ofMinutes(2));
    time.advance(Duration.ofMinutes(2));
    assertThat(limiter.start("a")).isNull();
    assertThat(limiter.finish("a", 1, BigDecimal.ZERO)).isEqualTo(Duration.ofMinutes(4));
    assertThat(limiter.start("a").retryAfter()).isEqualTo(Duration.ofMinutes(4));
  }

  @Test
  void theBackoffStopsAtItsMaximumAndIsForgottenAfterAQuietMaximum() {
    RateLimiter limiter = limiter(60, 600, 100);
    Duration last = Duration.ZERO;
    for (int i = 0; i < 10; i++) {
      assertThat(limiter.start("a")).isNull();
      last = limiter.finish("a", 1, BigDecimal.ZERO);
      time.advance(last);
    }
    assertThat(last).isEqualTo(Duration.ofHours(1));

    // A whole maximum without heavy questions: the next one starts over.
    time.advance(Duration.ofHours(1));
    assertThat(limiter.start("a")).isNull();
    assertThat(limiter.finish("a", 1, BigDecimal.ZERO)).isEqualTo(Duration.ofMinutes(1));
  }

  /**
   * RT-010: many IPs with one heavy question each (an attack) get the longest backoff, and the API
   * keeps answering everyone else; it never pauses for all.
   */
  @Test
  void manyHeavyQuestionsFromEveryoneGiveTheNextOneTheLongestBackoff() {
    RateLimiter limiter = limiter(5, 30, 100);
    for (int i = 0; i < 6; i++) {
      assertThat(limiter.start("ip-" + i)).isNull();
      assertThat(limiter.finish("ip-" + i, 1, BigDecimal.ZERO)).isEqualTo(Duration.ofMinutes(1));
    }
    assertThat(limiter.start("attacker")).isNull();
    assertThat(limiter.finish("attacker", 1, BigDecimal.ZERO)).isEqualTo(Duration.ofHours(1));

    ask(limiter, "someone-else", 0);
    // A minute later the count of heavy questions has refilled.
    time.advance(Duration.ofMinutes(1));
    assertThat(limiter.start("later")).isNull();
    assertThat(limiter.finish("later", 1, BigDecimal.ZERO)).isEqualTo(Duration.ofMinutes(1));
  }

  @Test
  void forgetsTheLeastRecentIpsPastTheLimit() {
    RateLimiter limiter = limiter(5, 30, 3);
    for (int i = 0; i < 10; i++) {
      ask(limiter, "ip-" + i, 0);
    }

    assertThat(limiter.trackedIps()).isEqualTo(3);
  }

  @Test
  void anIpThatSpentItsDailyShareWaitsUntilTomorrowAndOthersDoNot() {
    RateLimiter limiter = limiter(60, 600, 100);
    assertThat(limiter.start("a")).isNull();
    limiter.finish("a", 0, new BigDecimal("0.006"));
    assertThat(limiter.start("a")).isNull();
    limiter.finish("a", 0, new BigDecimal("0.004"));

    RateLimiter.Refusal refusal = limiter.start("a");
    assertThat(refusal.reason()).isEqualTo(Reason.SPENT);
    assertThat(refusal.retryAfter()).isEqualTo(Duration.ofHours(4));
    ask(limiter, "b", 0);

    clock.now = Instant.parse("2026-12-11T00:00:01Z");
    assertThat(limiter.start("a")).isNull();
  }

  /** Flooding the table with new addresses must not erase a penalty (finding: LRU eviction). */
  @Test
  void aClientInBackoffOrOutOfItsShareIsNotForgottenForNewcomers() {
    RateLimiter limiter = limiter(60, 600, 3);
    assertThat(limiter.start("heavy")).isNull();
    limiter.finish("heavy", 1, BigDecimal.ZERO);
    assertThat(limiter.start("spender")).isNull();
    limiter.finish("spender", 0, new BigDecimal("0.01"));
    for (int i = 0; i < 50; i++) {
      ask(limiter, "flood-" + i, 0);
    }

    assertThat(limiter.trackedIps()).isEqualTo(3);
    assertThat(limiter.start("heavy").reason()).isEqualTo(Reason.BACKOFF);
    assertThat(limiter.start("spender").reason()).isEqualTo(Reason.SPENT);
  }

  @Test
  void whenEveryClientIsHeldBackTheTableStillStaysBounded() {
    RateLimiter limiter = limiter(60, 600, 2);
    for (int i = 0; i < 5; i++) {
      assertThat(limiter.start("ip-" + i)).isNull();
      limiter.finish("ip-" + i, 1, BigDecimal.ZERO);
    }

    assertThat(limiter.trackedIps()).isEqualTo(2);
  }
}
