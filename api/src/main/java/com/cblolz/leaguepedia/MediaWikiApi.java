package com.cblolz.leaguepedia;

import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.stream.Collectors.joining;

import com.cblolz.Sleeper;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.time.InstantSource;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Supplier;
import java.util.zip.GZIPInputStream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Low-level access to the MediaWiki action API of Leaguepedia.
 *
 * <p>Every request goes through the same gate: a minimum interval between requests, retries with
 * exponential backoff on rate limits, HTTP 429/5xx and I/O errors, and an optional bot-password
 * login whose session cookie lives in the {@link HttpClient}'s cookie handler. Not meant for
 * concurrent use: calls are serialized.
 */
public final class MediaWikiApi {

  private static final Logger log = LoggerFactory.getLogger(MediaWikiApi.class);

  private final LeaguepediaProperties properties;
  private final HttpClient http;
  private final ObjectMapper json;
  private final InstantSource clock;
  private final Sleeper sleeper;

  private Instant lastRequestAt;
  private boolean loggedIn;
  private boolean announcedMode;

  public MediaWikiApi(
      LeaguepediaProperties properties,
      HttpClient http,
      ObjectMapper json,
      InstantSource clock,
      Sleeper sleeper) {
    this.properties = properties;
    this.http = http;
    this.json = json;
    this.clock = clock;
    this.sleeper = sleeper;
  }

  public synchronized boolean isLoggedIn() {
    return loggedIn;
  }

  /**
   * Runs a GET request and returns the parsed JSON body.
   *
   * @throws LeaguepediaException if the API keeps failing or returns a non-retryable error
   */
  public synchronized JsonNode get(Map<String, String> params) {
    announceModeOnce();
    if (properties.hasCredentials() && !loggedIn) {
      login();
    }
    String description = "action=" + params.get("action");
    try {
      return exchange(description, () -> getRequest(withSessionParams(params)));
    } catch (LeaguepediaException e) {
      boolean sessionExpired = loggedIn && e.code().filter("assertuserfailed"::equals).isPresent();
      if (!sessionExpired) {
        throw e;
      }
      log.info("Leaguepedia session expired; logging in again");
      loggedIn = false;
      login();
      return exchange(description, () -> getRequest(withSessionParams(params)));
    }
  }

  private void announceModeOnce() {
    if (announcedMode) {
      return;
    }
    announcedMode = true;
    if (properties.hasCredentials()) {
      log.info("Leaguepedia: using bot password login");
    } else {
      log.warn(
          "Leaguepedia: no bot password configured; running anonymously with {} between"
              + " requests (set LEAGUEPEDIA_BOT_USER and LEAGUEPEDIA_BOT_PASSWORD)",
          properties.intervalAnonymous());
    }
  }

  private void login() {
    JsonNode tokenResponse =
        exchange(
            "login token",
            () ->
                getRequest(
                    Map.of(
                        "action", "query", "meta", "tokens", "type", "login", "format", "json")));
    String token = tokenResponse.path("query").path("tokens").path("logintoken").asText("");
    if (token.isEmpty()) {
      throw new LeaguepediaException("Leaguepedia returned no login token");
    }
    JsonNode response =
        exchange(
            "login",
            () ->
                postRequest(
                    Map.of(
                        "action",
                        "login",
                        "lgname",
                        properties.botUser(),
                        "lgpassword",
                        properties.botPassword(),
                        "lgtoken",
                        token,
                        "format",
                        "json")));
    JsonNode result = response.path("login");
    if (!"Success".equals(result.path("result").asText())) {
      throw new LeaguepediaException(
          "Leaguepedia login failed for bot user %s: %s %s"
              .formatted(
                  properties.botUser(),
                  result.path("result").asText("?"),
                  result.path("reason").asText("")));
    }
    loggedIn = true;
    log.info("Leaguepedia: logged in");
  }

  private Map<String, String> withSessionParams(Map<String, String> params) {
    Map<String, String> all = new LinkedHashMap<>(params);
    all.put("format", "json");
    if (loggedIn) {
      // Makes the API fail with "assertuserfailed" instead of silently answering as anonymous.
      all.put("assert", "user");
    }
    return all;
  }

  private JsonNode exchange(String description, Supplier<HttpRequest> request) {
    for (int attempt = 0; ; attempt++) {
      String failure;
      Duration retryAfter = null;
      try {
        pace();
        HttpResponse<InputStream> response =
            http.send(request.get(), HttpResponse.BodyHandlers.ofInputStream());
        int status = response.statusCode();
        if (status == 200) {
          JsonNode body = readBody(response);
          JsonNode error = body.path("error");
          if (error.isMissingNode()) {
            return body;
          }
          String code = error.path("code").asText();
          if (!"ratelimited".equals(code)) {
            throw new LeaguepediaException(
                code,
                "Leaguepedia %s failed: %s (%s)"
                    .formatted(description, code, error.path("info").asText()),
                null);
          }
          failure = "ratelimited";
        } else {
          response.body().close();
          if (status != 429 && status < 500) {
            throw new LeaguepediaException(
                "Leaguepedia %s failed with HTTP %d".formatted(description, status));
          }
          failure = "HTTP " + status;
          retryAfter = retryAfter(response);
        }
      } catch (IOException e) {
        failure = e.toString();
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw new LeaguepediaException("Interrupted during Leaguepedia " + description, e);
      }
      if (attempt >= properties.maxRetries()) {
        throw new LeaguepediaException(
            "Leaguepedia %s still failing after %d retries: %s"
                .formatted(description, properties.maxRetries(), failure));
      }
      Duration wait = backoff(attempt, retryAfter);
      log.warn(
          "Leaguepedia {} failed ({}); retry {}/{} in {}s",
          description,
          failure,
          attempt + 1,
          properties.maxRetries(),
          wait.toSeconds());
      sleep(wait);
    }
  }

  private void pace() throws InterruptedException {
    Duration interval =
        properties.hasCredentials()
            ? properties.intervalLoggedIn()
            : properties.intervalAnonymous();
    if (lastRequestAt != null) {
      Duration wait = Duration.between(clock.instant(), lastRequestAt.plus(interval));
      if (wait.isPositive()) {
        sleeper.sleep(wait);
      }
    }
    lastRequestAt = clock.instant();
  }

  private void sleep(Duration duration) {
    try {
      sleeper.sleep(duration);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new LeaguepediaException("Interrupted while backing off from Leaguepedia", e);
    }
  }

  private Duration backoff(int attempt, Duration retryAfter) {
    Duration exponential = properties.initialBackoff().multipliedBy(1L << Math.min(attempt, 20));
    if (exponential.compareTo(properties.maxBackoff()) > 0) {
      exponential = properties.maxBackoff();
    }
    return retryAfter != null && retryAfter.compareTo(exponential) > 0 ? retryAfter : exponential;
  }

  private static Duration retryAfter(HttpResponse<?> response) {
    return response
        .headers()
        .firstValue("Retry-After")
        .filter(value -> value.strip().matches("\\d{1,6}"))
        .map(value -> Duration.ofSeconds(Long.parseLong(value.strip())))
        .orElse(null);
  }

  private JsonNode readBody(HttpResponse<InputStream> response) throws IOException {
    boolean gzip =
        response
            .headers()
            .firstValue("Content-Encoding")
            .filter("gzip"::equalsIgnoreCase)
            .isPresent();
    try (InputStream raw = response.body()) {
      return json.readTree(gzip ? new GZIPInputStream(raw) : raw);
    }
  }

  private HttpRequest getRequest(Map<String, String> params) {
    return baseRequest(URI.create(properties.apiUrl() + "?" + formEncode(params))).GET().build();
  }

  private HttpRequest postRequest(Map<String, String> params) {
    return baseRequest(properties.apiUrl())
        .header("Content-Type", "application/x-www-form-urlencoded")
        .POST(HttpRequest.BodyPublishers.ofString(formEncode(params)))
        .build();
  }

  private HttpRequest.Builder baseRequest(URI uri) {
    return HttpRequest.newBuilder(uri)
        .timeout(properties.requestTimeout())
        .header("User-Agent", properties.userAgent())
        .header("Accept-Encoding", "gzip");
  }

  static String formEncode(Map<String, String> params) {
    return params.entrySet().stream()
        .map(e ->
            URLEncoder.encode(e.getKey(), UTF_8) + "=" + URLEncoder.encode(e.getValue(), UTF_8))
        .collect(joining("&"));
  }
}
