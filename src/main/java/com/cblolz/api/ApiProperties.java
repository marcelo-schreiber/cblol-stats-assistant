package com.cblolz.api;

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
 * @param heavyCost questions charged for each SQL attempt that ran out of memory or time (it may
 *     have cost a new worker process: RT-010)
 * @param maxTrackedIps IPs kept in memory; the least recently seen are forgotten first
 * @param heavyPerMinute heavy queries per minute for all clients together before the API pauses
 * @param pause how long the API refuses questions after that
 * @param maxBodyBytes size of a request body
 */
@ConfigurationProperties(prefix = "api")
public record ApiProperties(
    ClientIpSource clientIp,
    int perMinute,
    int perHour,
    int heavyCost,
    int maxTrackedIps,
    int heavyPerMinute,
    Duration pause,
    int maxBodyBytes) {

  public ApiProperties {
    Objects.requireNonNull(clientIp, "api.client-ip");
    Objects.requireNonNull(pause, "api.pause");
    if (perMinute < 1
        || perHour < perMinute
        || heavyCost < 1
        || maxTrackedIps < 1
        || heavyPerMinute < 1
        || maxBodyBytes < 64) {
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
