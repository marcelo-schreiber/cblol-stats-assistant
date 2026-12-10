package com.cblolz.api;

import static org.assertj.core.api.Assertions.assertThat;

import com.cblolz.TestDatabase;
import com.cblolz.analyst.FakeLlmServer;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * The whole path over HTTP: the real app on a random port, the real worker process over the fixture
 * database, and a fake LLM provider. No network.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class AskApiIT {

  private static final FakeLlmServer LLM;

  static {
    try {
      LLM = new FakeLlmServer();
    } catch (IOException e) {
      throw new IllegalStateException(e);
    }
  }

  private static final ObjectMapper JSON = new ObjectMapper();
  private final HttpClient http = HttpClient.newHttpClient();

  @LocalServerPort private int port;

  @DynamicPropertySource
  static void properties(DynamicPropertyRegistry registry) {
    registry.add("query.database", () -> TestDatabase.fixture().toString());
    registry.add("llm.base-url", LLM::baseUrl);
    registry.add("llm.api-key", () -> "sk-test-key");
    registry.add("llm.retry-backoff", () -> "10ms");
    registry.add("api.client-ip", () -> "x-forwarded-for-last");
    registry.add("api.per-minute", () -> "3");
    registry.add("api.per-hour", () -> "3");
  }

  @AfterAll
  static void stop() {
    LLM.close();
  }

  private static String textReply(String text) {
    return "{\"text\": %s, \"items\": null}".formatted(JSON.valueToTree(text));
  }

  private static String sqlReply(String sql) {
    return "{\"sql\": %s, \"assumptions\": [\"Considerei todos os jogos.\"], \"cannot_answer\": null}"
        .formatted(JSON.valueToTree(sql));
  }

  private HttpResponse<String> post(String ip, HttpRequest.BodyPublisher body) throws Exception {
    return http.send(
        HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/ask"))
            .header("Content-Type", "application/json")
            .header("X-Forwarded-For", ip)
            .POST(body)
            .build(),
        HttpResponse.BodyHandlers.ofString());
  }

  private HttpResponse<String> ask(String ip, String question) throws Exception {
    String body = JSON.writeValueAsString(java.util.Map.of("question", question));
    return post(ip, HttpRequest.BodyPublishers.ofString(body));
  }

  private static JsonNode json(HttpResponse<String> response) throws IOException {
    return JSON.readTree(response.body());
  }

  @Test
  void answersAQuestionWithTheRowsOfTheDatabase() throws Exception {
    LLM.thenContent(sqlReply("SELECT count(*) AS games FROM games"))
        .thenContent(textReply("Houve 1 jogo."));

    HttpResponse<String> response = ask("10.0.0.1", "Quantos jogos houve?");

    assertThat(response.statusCode()).isEqualTo(200);
    JsonNode body = json(response);
    assertThat(body.path("answer").asText()).isEqualTo("Houve 1 jogo.");
    // The SQL stays on the server.
    assertThat(body.has("sql")).isFalse();
    assertThat(body.path("items").isArray()).isTrue();
    assertThat(body.path("data").path("columns").get(0).asText()).isEqualTo("games");
    assertThat(body.path("data").path("rows").get(0).get(0).asInt()).isOne();
    assertThat(body.path("assumptions").get(0).asText()).contains("todos os jogos");
  }

  @Test
  void aForbiddenSqlIsCorrectedBeforeAnswering() throws Exception {
    int before = LLM.requests().size();
    LLM.thenContent(sqlReply("SELECT getenv('HOME') AS home"))
        .thenContent(sqlReply("SELECT count(*) AS teams FROM teams"))
        .thenContent(textReply("São 2 times."));

    HttpResponse<String> response = ask("10.0.0.2", "Quantos times?");

    assertThat(response.statusCode()).isEqualTo(200);
    assertThat(json(response).path("answer").asText()).isEqualTo("São 2 times.");
    assertThat(LLM.requests().size() - before).isEqualTo(3);
    // The correction request carried the validator's reason, not the environment.
    assertThat(LLM.requests().get(before + 1).body().toString()).contains("getenv");
  }

  @Test
  void eachClientIpHasItsLimit() throws Exception {
    String refusal = "{\"sql\": null, \"assumptions\": [], \"cannot_answer\": \"Fora do banco.\"}";
    for (int i = 0; i < 3; i++) {
      LLM.thenContent(refusal);
      assertThat(ask("10.0.0.3", "Quem ganhou em 2024?").statusCode()).isEqualTo(200);
    }
    int before = LLM.requests().size();

    HttpResponse<String> limited = ask("10.0.0.3", "Quem ganhou em 2024?");

    assertThat(limited.statusCode()).isEqualTo(429);
    assertThat(json(limited).path("error").asText()).isEqualTo("RATE_LIMITED");
    assertThat(limited.headers().firstValue("Retry-After")).isPresent();
    assertThat(LLM.requests()).hasSize(before);
    // A forged first hop is still the same client.
    assertThat(ask("6.6.6.6, 10.0.0.3", "Oi?").statusCode()).isEqualTo(429);
  }

  private HttpResponse<String> fromOrigin(String origin, String path, String body)
      throws Exception {
    HttpRequest.Builder request =
        HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
            .header("Origin", origin)
            .header("X-Forwarded-For", "10.0.0.9");
    if (body == null) {
      request.GET();
    } else {
      request
          .header("Content-Type", "application/json")
          .POST(HttpRequest.BodyPublishers.ofString(body));
    }
    return http.send(request.build(), HttpResponse.BodyHandlers.ofString());
  }

  @Test
  void theSiteReadsEveryAnswerOfTheApiAndOtherSitesNone() throws Exception {
    String site = "https://cblolz.netlify.app";
    HttpResponse<String> status = fromOrigin(site, "/api/status", null);
    HttpResponse<String> tooLarge =
        fromOrigin(site, "/api/ask", "{\"question\": \"" + "x".repeat(5000) + "\"}");
    HttpResponse<String> missing = fromOrigin(site, "/api/nothing", null);

    assertThat(status.statusCode()).isEqualTo(200);
    assertThat(tooLarge.statusCode()).isEqualTo(413);
    assertThat(missing.statusCode()).isEqualTo(404);
    for (HttpResponse<String> response : java.util.List.of(status, tooLarge, missing)) {
      assertThat(response.headers().firstValue("Access-Control-Allow-Origin")).hasValue(site);
    }

    int before = LLM.requests().size();
    HttpResponse<String> evil =
        fromOrigin("https://evil.example", "/api/ask", "{\"question\": \"Quantos jogos?\"}");

    assertThat(evil.statusCode()).isEqualTo(403);
    assertThat(json(evil).path("error").asText()).isEqualTo("ORIGIN_NOT_ALLOWED");
    assertThat(evil.headers().firstValue("Access-Control-Allow-Origin")).isEmpty();
    assertThat(LLM.requests()).hasSize(before);
  }

  @Test
  void anLlmWithoutCreditIsUnavailable() throws Exception {
    LLM.thenStatus(402);

    HttpResponse<String> response = ask("10.0.0.4", "Quantos jogos?");

    assertThat(response.statusCode()).isEqualTo(503);
    assertThat(json(response).path("error").asText()).isEqualTo("UNAVAILABLE");
    assertThat(response.body()).doesNotContain("402", "sk-test-key");
  }

  @Test
  void malformedAndOversizedRequestsAreRefused() throws Exception {
    HttpResponse<String> malformed = post("10.0.0.5", HttpRequest.BodyPublishers.ofString("{oops"));
    assertThat(malformed.statusCode()).isEqualTo(400);
    assertThat(json(malformed).path("error").asText()).isEqualTo("INVALID_REQUEST");

    // Chunked (no Content-Length): counted while read.
    byte[] big =
        ("{\"question\": \"" + "x".repeat(10_000) + "\"}").getBytes(StandardCharsets.UTF_8);
    HttpResponse<String> chunked =
        post(
            "10.0.0.6",
            HttpRequest.BodyPublishers.ofInputStream(() -> new ByteArrayInputStream(big)));
    assertThat(chunked.statusCode()).isEqualTo(413);
    assertThat(json(chunked).path("error").asText()).isEqualTo("PAYLOAD_TOO_LARGE");

    HttpResponse<String> notFound =
        http.send(
            HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/nothing")).build(),
            HttpResponse.BodyHandlers.ofString());
    assertThat(notFound.statusCode()).isEqualTo(404);
    assertThat(json(notFound).path("error").asText()).isEqualTo("NOT_FOUND");
  }

  private HttpResponse<String> get(String path) throws Exception {
    return http.send(
        HttpRequest.newBuilder(URI.create("http://localhost:" + port + path)).build(),
        HttpResponse.BodyHandlers.ofString());
  }

  /** The front-end asks whether the worker is up before it lets anyone wait on a question. */
  @Test
  void statusSaysWhenTheWorkerIsReady() throws Exception {
    HttpResponse<String> response = get("/api/status");
    long deadline = System.nanoTime() + java.time.Duration.ofSeconds(30).toNanos();
    while (json(response).path("status").asText().equals("starting")
        && System.nanoTime() < deadline) {
      Thread.sleep(100);
      response = get("/api/status");
    }

    assertThat(response.statusCode()).isEqualTo(200);
    assertThat(response.headers().firstValue("Cache-Control")).hasValue("no-store");
    assertThat(response.body()).isEqualTo("{\"status\":\"ready\"}");
  }

  /** RT-012, RT-013: no Spring Boot error page and no actuator index; the health check stays. */
  @Test
  void errorPageAndActuatorIndexAnswerInTheApiFormat() throws Exception {
    for (String path : new String[] {"/error", "/actuator", "/actuator/env"}) {
      HttpResponse<String> response = get(path);
      assertThat(response.statusCode()).as(path).isEqualTo(404);
      assertThat(json(response).path("error").asText()).as(path).isEqualTo("NOT_FOUND");
      assertThat(response.body()).as(path).doesNotContain("timestamp", "_links", "status");
    }
    HttpResponse<String> health = get("/actuator/health");
    assertThat(health.statusCode()).isEqualTo(200);
    assertThat(json(health).path("status").asText()).isEqualTo("UP");
  }
}
