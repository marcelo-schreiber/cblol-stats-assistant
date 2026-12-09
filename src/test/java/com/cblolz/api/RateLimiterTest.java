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
            5,
            maxIps,
            6,
            Duration.ofSeconds(60),
            4096),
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
  void aHeavyQueryCostsMoreQuestions() {
    RateLimiter limiter = limiter(5, 30, 100);
    ask(limiter, "a", 1);

    // 1 + 5: the bucket is in debt; it takes over a minute to ask again.
    RateLimiter.Refusal refusal = limiter.start("a");
    assertThat(refusal.reason()).isEqualTo(Reason.LIMIT);
    assertThat(refusal.retryAfter()).isGreaterThan(Duration.ofSeconds(12));
  }

  @Test
  void tooManyHeavyQueriesFromEveryonePauseTheApi() {
    RateLimiter limiter = limiter(5, 30, 100);
    for (int i = 0; i < 6; i++) {
      ask(limiter, "ip-" + i, 1);
    }
    assertThat(limiter.start("fresh")).isNull();
    limiter.finish("fresh", 1);

    RateLimiter.Refusal refusal = limiter.start("another");
    assertThat(refusal.reason()).isEqualTo(Reason.PAUSED);
    assertThat(refusal.retryAfter()).isEqualTo(Duration.ofSeconds(60));
    time.advance(Duration.ofSeconds(61));
    ask(limiter, "another", 0);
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
