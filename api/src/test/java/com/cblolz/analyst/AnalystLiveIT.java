package com.cblolz.analyst;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

/**
 * Talks to the real LLM provider and the real database. Off by default (no network in the normal
 * build); run with {@code ./mvnw verify -Dllm.live=true -Dit.test=AnalystLiveIT -Dtest=NoUnitTests
 * -Dsurefire.failIfNoSpecifiedTests=false -Djacoco.skip=true}. Uses the key from the environment or
 * .env and needs data/cblolz.duckdb. Spends a fraction of a cent.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@EnabledIfSystemProperty(named = "llm.live", matches = "true")
class AnalystLiveIT {

  @Autowired private LlmProperties properties;
  @Autowired private Analyst analyst;

  /** The account endpoint checks the key without spending credit. */
  @Test
  void theKeyIsAccepted() throws Exception {
    HttpRequest request =
        HttpRequest.newBuilder(URI.create(properties.baseUrl() + "/v1/account/usage?limit=5"))
            .header("Authorization", "Bearer " + properties.apiKey())
            .timeout(Duration.ofSeconds(20))
            .build();
    HttpResponse<String> response =
        HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofString());

    assertThat(response.statusCode()).as("GET /v1/account/usage").isEqualTo(200);
    // The provider's own cost of the last calls, to compare with the estimate from tokens.
    String body = response.body();
    System.out.println("LIVE_ACCOUNT_USAGE " + body.substring(0, Math.min(3000, body.length())));
  }

  @Test
  void answersARealQuestion() {
    Answer answer = analyst.ask("Quantos jogos a LTA South teve em 2025?");

    System.out.println("LIVE_ANSWER " + answer.answer());
    System.out.println("LIVE_SQL " + answer.sql());
    System.out.println("LIVE_USAGE " + answer.usage());
    assertThat(answer.sql()).isNotBlank();
    assertThat(answer.data().rows()).isNotEmpty();
    assertThat(answer.answer()).contains("194");
  }
}
