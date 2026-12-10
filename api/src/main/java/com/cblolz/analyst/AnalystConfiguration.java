package com.cblolz.analyst;

import com.cblolz.query.SqlExecutor;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Clock;
import java.util.List;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;

/**
 * The analyst for the web app and the ask command (not for ingest and transform). Starts without an
 * API key; only a call then fails, with LLM_MISCONFIGURED.
 */
@Configuration(proxyBeanMethods = false)
@Profile("!ingest & !transform")
@EnableConfigurationProperties(LlmProperties.class)
class AnalystConfiguration {

  /** The configured model, then llm.fallback-models when the provider fails for it. */
  @Bean
  LlmClient llmClient(
      LlmProperties properties, @Value("${llm.fallback-models:}") List<String> fallbackModels) {
    return FallbackLlmClient.of(properties, fallbackModels, SpringAiLlmClient::new);
  }

  @Bean
  DailyBudget dailyBudget(LlmProperties properties) {
    return new DailyBudget(properties.dailyBudgetUsd(), Clock.systemUTC());
  }

  @Bean
  Analyst analyst(
      LlmClient llm,
      SqlExecutor executor,
      LlmProperties properties,
      DailyBudget budget,
      ObjectMapper json) {
    return new Analyst(llm, executor, properties, budget, json);
  }
}
