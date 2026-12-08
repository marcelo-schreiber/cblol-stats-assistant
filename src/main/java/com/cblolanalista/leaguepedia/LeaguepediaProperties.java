package com.cblolanalista.leaguepedia;

import java.net.URI;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Objects;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Settings for the Leaguepedia (lol.fandom.com) API client.
 *
 * <p>Credentials are a MediaWiki bot password ({@code User@BotName} + secret). They come from the
 * environment or the gitignored {@code .env}; without them the client runs anonymously, which
 * Leaguepedia rate-limits much harder.
 */
@ConfigurationProperties(prefix = "leaguepedia")
public record LeaguepediaProperties(
    URI apiUrl,
    String userAgent,
    String botUser,
    String botPassword,
    Duration intervalLoggedIn,
    Duration intervalAnonymous,
    int maxRetries,
    Duration initialBackoff,
    Duration maxBackoff,
    Duration requestTimeout,
    int cargoPageSize,
    int pageBatchSize,
    Path cacheDir) {

  public LeaguepediaProperties {
    Objects.requireNonNull(apiUrl, "leaguepedia.api-url");
    Objects.requireNonNull(userAgent, "leaguepedia.user-agent");
    Objects.requireNonNull(intervalLoggedIn, "leaguepedia.interval-logged-in");
    Objects.requireNonNull(intervalAnonymous, "leaguepedia.interval-anonymous");
    Objects.requireNonNull(initialBackoff, "leaguepedia.initial-backoff");
    Objects.requireNonNull(maxBackoff, "leaguepedia.max-backoff");
    Objects.requireNonNull(requestTimeout, "leaguepedia.request-timeout");
    Objects.requireNonNull(cacheDir, "leaguepedia.cache-dir");
    if (maxRetries < 0 || cargoPageSize < 1 || pageBatchSize < 1) {
      throw new IllegalArgumentException(
          "leaguepedia.max-retries must be >= 0 and page sizes must be >= 1");
    }
    botUser = unquote(botUser);
    botPassword = unquote(botPassword);
    if (botUser.isEmpty() != botPassword.isEmpty()) {
      throw new IllegalArgumentException(
          "Set both LEAGUEPEDIA_BOT_USER and LEAGUEPEDIA_BOT_PASSWORD, or neither");
    }
  }

  public boolean hasCredentials() {
    return !botUser.isEmpty();
  }

  /** Never prints the bot password. */
  @Override
  public String toString() {
    return "LeaguepediaProperties[apiUrl=%s, botUser=%s, botPassword=%s, cacheDir=%s]"
        .formatted(apiUrl, botUser, hasCredentials() ? "****" : "", cacheDir);
  }

  /** Accepts values written as {@code KEY="value"} in .env files. */
  private static String unquote(String value) {
    if (value == null) {
      return "";
    }
    String trimmed = value.strip();
    if (trimmed.length() >= 2
        && (trimmed.startsWith("\"") && trimmed.endsWith("\"")
            || trimmed.startsWith("'") && trimmed.endsWith("'"))) {
      return trimmed.substring(1, trimmed.length() - 1);
    }
    return trimmed;
  }
}
