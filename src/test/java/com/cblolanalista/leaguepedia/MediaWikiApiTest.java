package com.cblolanalista.leaguepedia;

import static com.cblolanalista.leaguepedia.FakeMediaWiki.OK;
import static com.cblolanalista.leaguepedia.FakeMediaWiki.RATE_LIMITED;
import static com.cblolanalista.leaguepedia.FakeMediaWiki.sequence;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.cblolanalista.leaguepedia.FakeMediaWiki.Request;
import com.cblolanalista.leaguepedia.FakeMediaWiki.Response;
import com.cblolanalista.leaguepedia.TestSupport.FakeTime;
import com.fasterxml.jackson.databind.JsonNode;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class MediaWikiApiTest {

  private static final Map<String, String> QUERY = Map.of("action", "query", "meta", "siteinfo");

  @TempDir Path cacheDir;
  private final FakeTime time = new FakeTime();

  @Test
  void anonymousRequestsArePacedAndIdentifyTheClient() throws Exception {
    try (FakeMediaWiki wiki = new FakeMediaWiki(request -> OK)) {
      MediaWikiApi api =
          TestSupport.api(TestSupport.properties(wiki.apiUrl(), cacheDir, false), time);

      api.get(QUERY);
      api.get(QUERY);

      assertThat(time.sleeps).containsExactly(Duration.ofSeconds(10));
      Request request = wiki.requests().get(0);
      assertThat(request.header("User-Agent")).isEqualTo("cblol-analista-tests");
      assertThat(request.param("format")).isEqualTo("json");
      assertThat(request.param("assert")).isNull();
      assertThat(api.isLoggedIn()).isFalse();
    }
  }

  @Test
  void retriesRateLimitedResponsesWithExponentialBackoff() throws Exception {
    try (FakeMediaWiki wiki = new FakeMediaWiki(sequence(RATE_LIMITED, RATE_LIMITED, OK))) {
      MediaWikiApi api =
          TestSupport.api(TestSupport.properties(wiki.apiUrl(), cacheDir, false), time);

      JsonNode body = api.get(QUERY);

      assertThat(body.has("batchcomplete")).isTrue();
      assertThat(time.sleeps).containsExactly(Duration.ofSeconds(30), Duration.ofSeconds(60));
      assertThat(wiki.requests()).hasSize(3);
    }
  }

  @Test
  void honorsRetryAfterOnHttp429AndRetriesServerErrors() throws Exception {
    Response tooMany = Response.status(429).withHeader("Retry-After", "120");
    try (FakeMediaWiki wiki = new FakeMediaWiki(sequence(tooMany, Response.status(503), OK))) {
      MediaWikiApi api =
          TestSupport.api(TestSupport.properties(wiki.apiUrl(), cacheDir, false), time);

      api.get(QUERY);

      assertThat(time.sleeps).containsExactly(Duration.ofSeconds(120), Duration.ofSeconds(60));
    }
  }

  @Test
  void givesUpAfterMaxRetries() throws Exception {
    try (FakeMediaWiki wiki = new FakeMediaWiki(request -> RATE_LIMITED)) {
      MediaWikiApi api =
          TestSupport.api(TestSupport.properties(wiki.apiUrl(), cacheDir, false), time);

      assertThatThrownBy(() -> api.get(QUERY))
          .isInstanceOf(LeaguepediaException.class)
          .hasMessageContaining("after 3 retries")
          .hasMessageContaining("ratelimited");
      assertThat(wiki.requests()).hasSize(4);
    }
  }

  @Test
  void failsFastOnNonRetryableErrors() throws Exception {
    Response badValue =
        Response.json("{\"error\":{\"code\":\"badvalue\",\"info\":\"Unrecognized value\"}}");
    try (FakeMediaWiki wiki = new FakeMediaWiki(sequence(badValue, Response.status(403)))) {
      MediaWikiApi api =
          TestSupport.api(TestSupport.properties(wiki.apiUrl(), cacheDir, false), time);

      assertThatThrownBy(() -> api.get(QUERY))
          .isInstanceOfSatisfying(
              LeaguepediaException.class, e -> assertThat(e.code()).contains("badvalue"));
      assertThatThrownBy(() -> api.get(QUERY))
          .isInstanceOf(LeaguepediaException.class)
          .hasMessageContaining("HTTP 403");
      assertThat(wiki.requests()).hasSize(2);
    }
  }

  @Test
  void decompressesGzipResponses() throws Exception {
    try (FakeMediaWiki wiki =
        new FakeMediaWiki(request -> Response.json("{\"answer\":42}").gzipped())) {
      MediaWikiApi api =
          TestSupport.api(TestSupport.properties(wiki.apiUrl(), cacheDir, false), time);

      assertThat(api.get(QUERY).path("answer").asInt()).isEqualTo(42);
      assertThat(wiki.requests().get(0).header("Accept-Encoding")).isEqualTo("gzip");
    }
  }

  @Test
  void logsInWithBotPasswordAndSendsTheSessionCookie() throws Exception {
    try (FakeMediaWiki wiki = new FakeMediaWiki(loginFlow(request -> OK))) {
      MediaWikiApi api =
          TestSupport.api(TestSupport.properties(wiki.apiUrl(), cacheDir, true), time);

      api.get(QUERY);

      assertThat(wiki.requests()).hasSize(3);
      Request login = wiki.requests().get(1);
      assertThat(login.method()).isEqualTo("POST");
      assertThat(login.param("lgname")).isEqualTo(TestSupport.BOT_USER);
      assertThat(login.param("lgpassword")).isEqualTo(TestSupport.BOT_PASSWORD);
      assertThat(login.param("lgtoken")).isEqualTo("token+\\");
      Request query = wiki.requests().get(2);
      assertThat(query.param("assert")).isEqualTo("user");
      assertThat(query.header("Cookie")).contains("session=s1");
      assertThat(api.isLoggedIn()).isTrue();
      // Logged-in pacing: 2s between each of the three requests.
      assertThat(time.sleeps).containsExactly(Duration.ofSeconds(2), Duration.ofSeconds(2));
    }
  }

  @Test
  void loginFailureIsReportedWithoutThePassword() throws Exception {
    Response failed =
        Response.json(
            "{\"login\":{\"result\":\"Failed\",\"reason\":\"Incorrect username or password\"}}");
    try (FakeMediaWiki wiki = new FakeMediaWiki(loginFlow(failed, request -> OK))) {
      MediaWikiApi api =
          TestSupport.api(TestSupport.properties(wiki.apiUrl(), cacheDir, true), time);

      assertThatThrownBy(() -> api.get(QUERY))
          .isInstanceOf(LeaguepediaException.class)
          .hasMessageContaining("Failed")
          .hasMessageContaining("Incorrect username or password")
          .message()
          .doesNotContain(TestSupport.BOT_PASSWORD);
      assertThat(api.isLoggedIn()).isFalse();
    }
  }

  @Test
  void logsInAgainWhenTheSessionExpires() throws Exception {
    AtomicInteger dataRequests = new AtomicInteger();
    Response expired =
        Response.json("{\"error\":{\"code\":\"assertuserfailed\",\"info\":\"Not logged in\"}}");
    try (FakeMediaWiki wiki =
        new FakeMediaWiki(
            loginFlow(request -> dataRequests.getAndIncrement() == 0 ? expired : OK))) {
      MediaWikiApi api =
          TestSupport.api(TestSupport.properties(wiki.apiUrl(), cacheDir, true), time);

      api.get(QUERY);

      // token, login, expired query, token, login, query
      assertThat(wiki.requests()).hasSize(6);
      assertThat(wiki.requests().get(4).param("action")).isEqualTo("login");
      assertThat(api.isLoggedIn()).isTrue();
    }
  }

  private static Function<Request, Response> loginFlow(Function<Request, Response> otherwise) {
    return loginFlow(Response.json("{\"login\":{\"result\":\"Success\"}}"), otherwise);
  }

  private static Function<Request, Response> loginFlow(
      Response loginResult, Function<Request, Response> otherwise) {
    return request -> {
      if ("tokens".equals(request.param("meta"))) {
        return Response.json("{\"query\":{\"tokens\":{\"logintoken\":\"token+\\\\\"}}}")
            .withHeader("Set-Cookie", "session=s1; Path=/");
      }
      if ("login".equals(request.param("action"))) {
        return loginResult;
      }
      return otherwise.apply(request);
    };
  }
}
