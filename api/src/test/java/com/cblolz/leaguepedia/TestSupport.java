package com.cblolz.leaguepedia;

import com.cblolz.Sleeper;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.CookieManager;
import java.net.URI;
import java.net.http.HttpClient;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.InstantSource;
import java.util.ArrayList;
import java.util.List;

public final class TestSupport {

  /** A clock that only moves when something sleeps on it, recording every sleep. */
  public static final class FakeTime implements InstantSource, Sleeper {
    private Instant now = Instant.parse("2026-01-01T00:00:00Z");
    final List<Duration> sleeps = new ArrayList<>();

    @Override
    public Instant instant() {
      return now;
    }

    @Override
    public void sleep(Duration duration) {
      sleeps.add(duration);
      now = now.plus(duration);
    }
  }

  static final String BOT_USER = "Tester@cblolz";
  static final String BOT_PASSWORD = "not-a-real-password";

  private TestSupport() {}

  public static LeaguepediaProperties properties(
      URI apiUrl, Path cacheDir, boolean withCredentials) {
    return new LeaguepediaProperties(
        apiUrl,
        "cblolz-tests",
        withCredentials ? BOT_USER : "",
        withCredentials ? BOT_PASSWORD : "",
        Duration.ofSeconds(2),
        Duration.ofSeconds(10),
        3,
        Duration.ofSeconds(30),
        Duration.ofMinutes(5),
        Duration.ofSeconds(5),
        2,
        2,
        cacheDir);
  }

  static MediaWikiApi api(LeaguepediaProperties properties, FakeTime time) {
    HttpClient http =
        HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .cookieHandler(new CookieManager())
            .build();
    return new MediaWikiApi(properties, http, new ObjectMapper(), time, time);
  }

  public static LeaguepediaClient client(LeaguepediaProperties properties, FakeTime time) {
    return new LeaguepediaClient(
        api(properties, time),
        new DiskCache(properties.cacheDir()),
        new ObjectMapper(),
        properties);
  }
}
