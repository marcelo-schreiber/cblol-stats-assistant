package com.cblolz.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.FilterChain;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.web.filter.CorsFilter;

/** The CORS filter of /api/*: only the configured origins, refusals in the API's format. */
class ApiCorsTest {

  private static final String SITE = "https://cblolz.netlify.app";
  private static final ObjectMapper JSON = new ObjectMapper();

  private final CorsFilter filter =
      ApiCors.filter(new CorsProperties(List.of(SITE, "https://cblolz.com")), JSON);

  private record Result(MockHttpServletResponse response, boolean passed) {}

  private Result run(MockHttpServletRequest request) throws Exception {
    MockHttpServletResponse response = new MockHttpServletResponse();
    MockFilterChain chain = new MockFilterChain();
    filter.doFilter(request, response, chain);
    return new Result(response, chain.getRequest() != null);
  }

  private static MockHttpServletRequest request(String method, String origin) {
    MockHttpServletRequest request = new MockHttpServletRequest(method, "/api/ask");
    request.setServerName("cblolz.onrender.com");
    request.setScheme("https");
    request.setServerPort(443);
    if (origin != null) {
      request.addHeader("Origin", origin);
    }
    return request;
  }

  private static MockHttpServletRequest preflight(String origin) {
    MockHttpServletRequest request = request("OPTIONS", origin);
    request.addHeader("Access-Control-Request-Method", "POST");
    request.addHeader("Access-Control-Request-Headers", "content-type");
    return request;
  }

  @Test
  void thePreflightOfTheSiteIsAnswered() throws Exception {
    Result result = run(preflight(SITE));

    assertThat(result.response().getStatus()).isEqualTo(200);
    assertThat(result.passed()).isFalse();
    assertThat(result.response().getHeader("Access-Control-Allow-Origin")).isEqualTo(SITE);
    assertThat(result.response().getHeader("Access-Control-Allow-Methods")).contains("POST");
    assertThat(result.response().getHeader("Access-Control-Allow-Headers"))
        .containsIgnoringCase("content-type");
    assertThat(result.response().getHeader("Access-Control-Allow-Credentials")).isNull();
    assertThat(result.response().getHeader("Access-Control-Max-Age")).isEqualTo("3600");
  }

  @Test
  void aRequestOfTheSiteSeesRetryAfter() throws Exception {
    Result result = run(request("POST", "https://cblolz.com"));

    assertThat(result.passed()).isTrue();
    assertThat(result.response().getHeader("Access-Control-Allow-Origin"))
        .isEqualTo("https://cblolz.com");
    assertThat(result.response().getHeader("Access-Control-Expose-Headers"))
        .isEqualTo("Retry-After");
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "https://evil.example",
        "https://cblolz.netlify.app.evil.example",
        "http://cblolz.netlify.app",
        "null"
      })
  void anyOtherOriginIsRefusedBeforeTheApi(String origin) throws Exception {
    for (MockHttpServletRequest request :
        Arrays.asList(request("POST", origin), preflight(origin))) {
      Result result = run(request);

      assertThat(result.passed()).isFalse();
      assertThat(result.response().getStatus()).isEqualTo(403);
      assertThat(result.response().getHeader("Access-Control-Allow-Origin")).isNull();
      var body = JSON.readTree(result.response().getContentAsByteArray());
      assertThat(body.path("error").asText()).isEqualTo("ORIGIN_NOT_ALLOWED");
      assertThat(body.path("message").asText()).isEqualTo(ApiCors.FORBIDDEN_MESSAGE);
    }
  }

  @Test
  void aPreflightAskingForAnotherMethodOrHeaderIsRefused() throws Exception {
    MockHttpServletRequest delete = request("OPTIONS", SITE);
    delete.addHeader("Access-Control-Request-Method", "DELETE");
    MockHttpServletRequest header = preflight(SITE);
    header.removeHeader("Access-Control-Request-Headers");
    header.addHeader("Access-Control-Request-Headers", "authorization");

    assertThat(run(delete).response().getStatus()).isEqualTo(403);
    assertThat(run(header).response().getStatus()).isEqualTo(403);
  }

  @Test
  void requestsWithoutAnOriginPassUntouched() throws Exception {
    Result result = run(request("POST", null));

    assertThat(result.passed()).isTrue();
    assertThat(result.response().getHeader("Access-Control-Allow-Origin")).isNull();
  }

  @Test
  void withNoOriginsConfiguredEveryCrossOriginRequestIsRefused() throws Exception {
    FilterChain chain = new MockFilterChain();
    MockHttpServletResponse response = new MockHttpServletResponse();

    ApiCors.filter(new CorsProperties(null), JSON).doFilter(request("POST", SITE), response, chain);

    assertThat(response.getStatus()).isEqualTo(403);
  }

  @Test
  void blankEntriesAreIgnored() {
    assertThat(new CorsProperties(List.of(" https://cblolz.com ", "")).allowedOrigins())
        .containsExactly("https://cblolz.com");
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "*",
        "https://*.netlify.app",
        "https://cblolz.netlify.app/",
        "https://cblolz.netlify.app/path",
        "http://cblolz.netlify.app",
        "cblolz.netlify.app",
        "https://"
      })
  void wildcardsPathsAndPlainHttpAreRefusedAtStartup(String origin) {
    assertThatThrownBy(() -> new CorsProperties(List.of(origin)))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("api.cors.allowed-origins");
  }
}
