package com.cblolz.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.cblolz.analyst.Analyst;
import com.cblolz.analyst.AnalystException;
import com.cblolz.analyst.Answer;
import com.cblolz.analyst.DailyBudget;
import com.cblolz.analyst.QueryFeedback;
import com.cblolz.api.ApiProperties.ClientIpSource;
import com.cblolz.query.QueryResult;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

/** POST /api/ask over MockMvc, with the analyst simulated: shapes, statuses and limits. */
class AskControllerTest {

  private final Analyst analyst = mock(Analyst.class);
  private final ApiProperties properties =
      new ApiProperties(
          ClientIpSource.X_FORWARDED_FOR_LAST,
          3,
          30,
          new BigDecimal("0.01"),
          Duration.ofMinutes(1),
          Duration.ofHours(1),
          100,
          6,
          256,
          2,
          Duration.ofMillis(200));
  private final RateLimiter limiter = new RateLimiter(properties);
  private final ApiMetrics metrics =
      new ApiMetrics(new DailyBudget(new BigDecimal("0.11"), Clock.systemUTC()), false);
  private final MockMvc mvc =
      MockMvcBuilders.standaloneSetup(new AskController(analyst, limiter, properties, metrics))
          .setControllerAdvice(
              new ApiExceptionHandler(
                  Clock.fixed(Instant.parse("2026-12-09T23:00:00Z"), ZoneOffset.UTC)))
          .addFilters(new BodySizeFilter(properties.maxBodyBytes(), new ObjectMapper()))
          .build();

  private static Answer answer(int heavy) {
    return new Answer(
        "A LTA South 2025 teve 194 jogos.",
        "SELECT count(*) AS games FROM games",
        List.of("Considerei todos os torneios."),
        new QueryResult(
            List.of(new QueryResult.Column("games", "BIGINT")),
            List.of(List.of(194L)),
            Set.of(QueryResult.Truncation.ROWS)),
        new Answer.Usage(
            "qwen3-7-flash",
            false,
            2,
            1,
            heavy,
            6000,
            5000,
            100,
            0,
            new BigDecimal("0.0001"),
            3000));
  }

  private static AnalystException failure(AnalystException.Kind kind) {
    return new AnalystException(kind, "detail for the log");
  }

  private org.springframework.test.web.servlet.ResultActions ask(String ip, String body)
      throws Exception {
    return mvc.perform(
        post("/api/ask")
            .header("X-Forwarded-For", ip)
            .contentType(MediaType.APPLICATION_JSON)
            .content(body));
  }

  @Test
  void answersWithTheAssumptionsAndTheRowsButNotTheSql() throws Exception {
    when(analyst.ask("Quantos jogos?")).thenReturn(answer(0));

    ask("1.1.1.1", "{\"question\": \"Quantos jogos?\"}")
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.answer").value("A LTA South 2025 teve 194 jogos."))
        .andExpect(jsonPath("$.sql").doesNotExist())
        .andExpect(jsonPath("$.items").isEmpty())
        .andExpect(jsonPath("$.assumptions[0]").value("Considerei todos os torneios."))
        .andExpect(jsonPath("$.data.columns[0]").value("games"))
        .andExpect(jsonPath("$.data.rows[0][0]").value(194))
        .andExpect(jsonPath("$.notes[0]").value(QueryFeedback.note(QueryResult.Truncation.ROWS)))
        // Cost and tokens stay in the log.
        .andExpect(jsonPath("$.usage").doesNotExist());
  }

  /** What a question spent counts against its IP's daily share, failed questions included. */
  @Test
  void anIpThatSpentItsShareOfTheDayGetsDailyLimit() throws Exception {
    when(analyst.ask("cara"))
        .thenThrow(failure(AnalystException.Kind.NO_VALID_SQL).withCostUsd(new BigDecimal("0.01")));

    ask("3.0.0.1", "{\"question\": \"cara\"}").andExpect(status().isUnprocessableEntity());
    ask("3.0.0.1", "{\"question\": \"cara\"}")
        .andExpect(status().isTooManyRequests())
        .andExpect(jsonPath("$.error").value("DAILY_LIMIT"))
        .andExpect(header().exists("Retry-After"));
    // Another IP still asks.
    when(analyst.ask("Quantos jogos?")).thenReturn(answer(0));
    ask("3.0.0.2", "{\"question\": \"Quantos jogos?\"}").andExpect(status().isOk());
  }

  /** C2: two questions at a time from everyone; the third waits a little, then gets 503 BUSY. */
  @Test
  void aThirdQuestionAtTheSameTimeIsBusyAndFreeSlotsAreReused() throws Exception {
    CountDownLatch running = new CountDownLatch(2);
    CountDownLatch release = new CountDownLatch(1);
    when(analyst.ask("lenta"))
        .thenAnswer(call -> {
          running.countDown();
          release.await(10, TimeUnit.SECONDS);
          return answer(0);
        });
    when(analyst.ask("rápida")).thenReturn(answer(0));
    try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
      Future<Integer> first = pool.submit(() -> statusOf("2.0.0.1", "lenta"));
      Future<Integer> second = pool.submit(() -> statusOf("2.0.0.2", "lenta"));
      assertThat(running.await(5, TimeUnit.SECONDS)).isTrue();

      ask("2.0.0.3", "{\"question\": \"rápida\"}")
          .andExpect(status().isServiceUnavailable())
          .andExpect(header().exists("Retry-After"))
          .andExpect(jsonPath("$.error").value("BUSY"));

      release.countDown();
      assertThat(first.get(5, TimeUnit.SECONDS)).isEqualTo(200);
      assertThat(second.get(5, TimeUnit.SECONDS)).isEqualTo(200);
    }
    ask("2.0.0.4", "{\"question\": \"rápida\"}").andExpect(status().isOk());
  }

  /** D7: what happened is counted, without who asked or what. */
  @Test
  void countsOutcomesForTheStatsLine() throws Exception {
    when(analyst.ask("a")).thenReturn(answer(1));
    when(analyst.ask("b")).thenThrow(failure(AnalystException.Kind.TIMEOUT));
    ask("3.0.0.1", "{\"question\": \"a\"}").andExpect(status().isOk());
    ask("3.0.0.2", "{\"question\": \"b\"}").andExpect(status().isGatewayTimeout());

    assertThat(metrics.drain())
        .containsEntry("OK", 1L)
        .containsEntry("TIMEOUT", 1L)
        .containsEntry("HEAVY_QUERY", 1L);
    assertThat(metrics.summary()).isNull();
  }

  private int statusOf(String ip, String question) throws Exception {
    return ask(ip, "{\"question\": \"" + question + "\"}").andReturn().getResponse().getStatus();
  }

  @Test
  void aQuestionTheDataCannotAnswerHasNoSqlNorData() throws Exception {
    when(analyst.ask(any()))
        .thenReturn(
            new Answer(
                "O banco não tem vendas.",
                null,
                List.of(),
                null,
                new Answer.Usage("m", false, 1, 1, 0, 1, 0, 1, 0, BigDecimal.ZERO, 1)));

    ask("1.1.1.2", "{\"question\": \"Quem vendeu mais?\"}")
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.answer").value("O banco não tem vendas."))
        .andExpect(jsonPath("$.sql").doesNotExist())
        .andExpect(jsonPath("$.data").isEmpty())
        .andExpect(jsonPath("$.notes").isEmpty());
  }

  /** RT-014: a question that is not a JSON string never reaches the analyst. */
  @ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(
      strings = {"123", "1.5", "true", "[\"Quantos jogos?\"]", "{\"q\": 1}"})
  void aQuestionThatIsNotAStringIsAnInvalidRequest(String value) throws Exception {
    mvc.perform(
            post("/api/ask")
                .contentType(MediaType.APPLICATION_JSON)
                .header("X-Forwarded-For", "10.9.9.9")
                .content("{\"question\": " + value + "}"))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.error").value("INVALID_REQUEST"));
    verify(analyst, never()).ask(any());
  }

  @ParameterizedTest
  @CsvSource({
    "INVALID_QUESTION, 400, INVALID_QUESTION, ",
    "BUDGET_EXCEEDED, 429, DAILY_LIMIT, 3600",
    "NO_VALID_SQL, 422, NO_VALID_SQL, ",
    "TIMEOUT, 504, TIMEOUT, ",
    "BUSY, 503, BUSY, 5",
    "LLM_UNAVAILABLE, 503, UNAVAILABLE, 30",
    "LLM_OUT_OF_CREDIT, 503, UNAVAILABLE, 300",
    "LLM_MISCONFIGURED, 503, UNAVAILABLE, 300",
    "DATA_UNAVAILABLE, 503, UNAVAILABLE, 300"
  })
  void analystFailuresBecomeApiErrors(
      AnalystException.Kind kind, int status, String code, String retryAfter) throws Exception {
    AnalystException failure = failure(kind);
    when(analyst.ask(any())).thenThrow(failure);

    var result =
        ask("2.2.2." + kind.ordinal(), "{\"question\": \"x\"}")
            .andExpect(status().is(status))
            .andExpect(jsonPath("$.error").value(code))
            .andExpect(jsonPath("$.message").value(failure.userMessage()));
    if (retryAfter == null) {
      result.andExpect(header().doesNotExist("Retry-After"));
    } else {
      result.andExpect(header().string("Retry-After", retryAfter));
    }
  }

  @Test
  void eachIpHasALimitAndIsToldWhenToComeBack() throws Exception {
    when(analyst.ask(any())).thenReturn(answer(0));
    for (int i = 0; i < 3; i++) {
      ask("3.3.3.3", "{\"question\": \"q\"}").andExpect(status().isOk());
    }

    ask("3.3.3.3", "{\"question\": \"q\"}")
        .andExpect(status().isTooManyRequests())
        .andExpect(jsonPath("$.error").value("RATE_LIMITED"))
        .andExpect(header().exists("Retry-After"));
    // Forging an earlier X-Forwarded-For entry does not make a new client.
    ask("9.9.9.9, 3.3.3.3", "{\"question\": \"q\"}").andExpect(status().isTooManyRequests());
    ask("3.3.3.4", "{\"question\": \"q\"}").andExpect(status().isOk());
  }

  @Test
  void aHeavyQueryPutsTheIpInBackoff() throws Exception {
    when(analyst.ask(any())).thenReturn(answer(1));
    ask("4.4.4.4", "{\"question\": \"q\"}").andExpect(status().isOk());

    ask("4.4.4.4", "{\"question\": \"q\"}")
        .andExpect(status().isTooManyRequests())
        .andExpect(jsonPath("$.error").value("RATE_LIMITED"))
        .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("exigiu")))
        .andExpect(header().string("Retry-After", "60"));
    // Other clients go on.
    when(analyst.ask(any())).thenReturn(answer(0));
    ask("4.4.4.6", "{\"question\": \"q\"}").andExpect(status().isOk());
  }

  @Test
  void aFailedHeavyQueryChargesTheIpToo() throws Exception {
    when(analyst.ask(any()))
        .thenThrow(failure(AnalystException.Kind.NO_VALID_SQL).withHeavyQueries(2));

    ask("4.4.4.5", "{\"question\": \"q\"}").andExpect(status().isUnprocessableEntity());
    ask("4.4.4.5", "{\"question\": \"q\"}").andExpect(status().isTooManyRequests());
  }

  @Test
  void badRequestsGetAClearErrorAndNeverReachTheAnalyst() throws Exception {
    ask("5.5.5.5", "{not json")
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.error").value("INVALID_REQUEST"));
    mvc.perform(post("/api/ask").contentType(MediaType.TEXT_PLAIN).content("Quantos jogos?"))
        .andExpect(status().isUnsupportedMediaType())
        .andExpect(jsonPath("$.error").value("INVALID_REQUEST"));
    mvc.perform(get("/api/ask"))
        .andExpect(status().isMethodNotAllowed())
        .andExpect(jsonPath("$.error").value("METHOD_NOT_ALLOWED"));
    verify(analyst, never()).ask(any());
  }

  @Test
  void bigBodiesAreRefusedBeforeParsing() throws Exception {
    String big = "{\"question\": \"" + "x".repeat(300) + "\"}";

    ask("6.6.6.6", big)
        .andExpect(status().isPayloadTooLarge())
        .andExpect(jsonPath("$.error").value("PAYLOAD_TOO_LARGE"));
    verify(analyst, never()).ask(any());
  }

  @Test
  void unexpectedErrorsSayNothingInternal() throws Exception {
    when(analyst.ask(any())).thenThrow(new IllegalStateException("/home/secret/path"));

    ask("7.7.7.7", "{\"question\": \"q\"}")
        .andExpect(status().isInternalServerError())
        .andExpect(jsonPath("$.error").value("INTERNAL"))
        .andExpect(jsonPath("$.message").value(ApiExceptionHandler.INTERNAL));
  }
}
