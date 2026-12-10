package com.cblolz.api;

import static org.assertj.core.api.Assertions.assertThat;

import com.cblolz.api.ApiProperties.ClientIpSource;
import com.cblolz.api.RateLimiter.Reason;
import io.github.bucket4j.TimeMeter;
import java.time.Duration;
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

  private final FakeTime time = new FakeTime();

  private RateLimiter limiter(int perMinute, int perHour, int maxIps) {
    return new RateLimiter(
        new ApiProperties(
            ClientIpSource.REMOTE_ADDR,
            perMinute,
            perHour,
            Duration.ofMinutes(1),
            Duration.ofHours(1),
            maxIps,
            6,
            4096,
            2,
            Duration.ofMillis(200)),
        time);
  }

  private static void ask(RateLimiter limiter, String ip, int heavy) {
    assertThat(limiter.start(ip)).as("question of " + ip).isNull();
    limiter.finish(ip, heavy);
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
    limiter.finish("a", 0);
    assertThat(limiter.start("a")).isNull();
  }

  @Test
  void aHeavyQuestionPutsOnlyItsIpInABackoffThatDoubles() {
    RateLimiter limiter = limiter(5, 30, 100);
    assertThat(limiter.start("a")).isNull();
    assertThat(limiter.finish("a", 1)).isEqualTo(Duration.ofMinutes(1));

    RateLimiter.Refusal refusal = limiter.start("a");
    assertThat(refusal.reason()).isEqualTo(Reason.BACKOFF);
    assertThat(refusal.retryAfter()).isEqualTo(Duration.ofMinutes(1));
    // Nobody else waits.
    ask(limiter, "b", 0);

    time.advance(Duration.ofMinutes(1));
    assertThat(limiter.start("a")).isNull();
    assertThat(limiter.finish("a", 1)).isEqualTo(Duration.ofMinutes(2));
    time.advance(Duration.ofMinutes(2));
    assertThat(limiter.start("a")).isNull();
    assertThat(limiter.finish("a", 1)).isEqualTo(Duration.ofMinutes(4));
    assertThat(limiter.start("a").retryAfter()).isEqualTo(Duration.ofMinutes(4));
  }

  @Test
  void theBackoffStopsAtItsMaximumAndIsForgottenAfterAQuietMaximum() {
    RateLimiter limiter = limiter(60, 600, 100);
    Duration last = Duration.ZERO;
    for (int i = 0; i < 10; i++) {
      assertThat(limiter.start("a")).isNull();
      last = limiter.finish("a", 1);
      time.advance(last);
    }
    assertThat(last).isEqualTo(Duration.ofHours(1));

    // A whole maximum without heavy questions: the next one starts over.
    time.advance(Duration.ofHours(1));
    assertThat(limiter.start("a")).isNull();
    assertThat(limiter.finish("a", 1)).isEqualTo(Duration.ofMinutes(1));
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
      assertThat(limiter.finish("ip-" + i, 1)).isEqualTo(Duration.ofMinutes(1));
    }
    assertThat(limiter.start("attacker")).isNull();
    assertThat(limiter.finish("attacker", 1)).isEqualTo(Duration.ofHours(1));

    ask(limiter, "someone-else", 0);
    // A minute later the count of heavy questions has refilled.
    time.advance(Duration.ofMinutes(1));
    assertThat(limiter.start("later")).isNull();
    assertThat(limiter.finish("later", 1)).isEqualTo(Duration.ofMinutes(1));
  }

  @Test
  void forgetsTheLeastRecentIpsPastTheLimit() {
    RateLimiter limiter = limiter(5, 30, 3);
    for (int i = 0; i < 10; i++) {
      ask(limiter, "ip-" + i, 0);
    }

    assertThat(limiter.trackedIps()).isEqualTo(3);
  }
}
