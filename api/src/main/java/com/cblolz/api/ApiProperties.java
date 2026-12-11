package com.cblolz.api;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.Objects;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Limits of the public API, under {@code api} in application.yml. The LLM is the most expensive
 * resource and a question can cost a new worker process, so every client IP has a budget.
 *
 * @param clientIp where the client's IP comes from
 * @param perMinute questions per IP per minute
 * @param perHour questions per IP per hour
 * @param perIpDailyUsd LLM spending per IP per UTC day, a share of {@code llm.daily-budget-usd}: a
 *     few IPs cannot spend the whole day's cap for everyone
 * @param heavyBackoff how long an IP waits after a question whose SQL ran out of memory or time (it
 *     may have cost a new worker process: RT-010); doubled at each new one
 * @param heavyBackoffMax the longest such wait; an IP's heavy questions are forgotten after this
 *     long without one
 * @param maxTrackedIps IPs kept in memory; the least recently seen are forgotten first
 * @param heavyPerMinute heavy questions per minute from everyone together above which the next
 *     heavy one waits {@code heavyBackoffMax} straight away (an attack from many IPs)
 * @param maxBodyBytes size of a request body
 * @param maxConcurrentQuestions questions answered at the same time, from everyone together (each
 *     holds LLM calls and SQL; Render's free plan has 0.1 CPU)
 * @param questionWait how long a question waits for a free slot before a 503 BUSY
 */
@ConfigurationProperties(prefix = "api")
public record ApiProperties(
    ClientIpSource clientIp,
    int perMinute,
    int perHour,
    BigDecimal perIpDailyUsd,
    Duration heavyBackoff,
    Duration heavyBackoffMax,
    int maxTrackedIps,
    int heavyPerMinute,
    int maxBodyBytes,
    int maxConcurrentQuestions,
    Duration questionWait) {

  public ApiProperties {
    Objects.requireNonNull(clientIp, "api.client-ip");
    Objects.requireNonNull(perIpDailyUsd, "api.per-ip-daily-usd");
    if (perIpDailyUsd.signum() <= 0) {
      throw new IllegalArgumentException("api.per-ip-daily-usd must be positive");
    }
    Objects.requireNonNull(heavyBackoff, "api.heavy-backoff");
    Objects.requireNonNull(heavyBackoffMax, "api.heavy-backoff-max");
    Objects.requireNonNull(questionWait, "api.question-wait");
    if (heavyBackoff.isNegative()
        || heavyBackoff.isZero()
        || heavyBackoffMax.compareTo(heavyBackoff) < 0) {
      throw new IllegalArgumentException(
          "api.heavy-backoff must be positive and at most api.heavy-backoff-max");
    }
    if (perMinute < 1
        || perHour < perMinute
        || maxTrackedIps < 1
        || heavyPerMinute < 1
        || maxBodyBytes < 64
        || maxConcurrentQuestions < 1
        || questionWait.isNegative()) {
      throw new IllegalArgumentException("api.* limits must be positive (per-hour >= per-minute)");
    }
  }

  /** Where the client's IP comes from. */
  public enum ClientIpSource {
    /** The TCP peer: right when nothing sits in front of the app (local runs). */
    REMOTE_ADDR,
    /**
     * The last entry of X-Forwarded-For, the one the platform's proxy (Render) appends. The first
     * entries come from the client and can be forged.
     */
    X_FORWARDED_FOR_LAST
  }
}
