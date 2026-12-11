package com.cblolz.analyst;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.cblolz.analyst.LlmProperties.StructuredOutput;
import com.cblolz.analyst.LlmProperties.Thinking;
import com.cblolz.analyst.LlmProperties.ThinkingLimit;
import java.math.BigDecimal;
import java.time.Duration;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.ConfigurationPropertySources;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.MutablePropertySources;
import org.springframework.core.env.PropertySource;
import org.springframework.core.io.ClassPathResource;

/** The llm block of application.yml, as Spring binds it. */
class LlmPropertiesTest {

  static LlmProperties bind(Map<String, Object> overrides) throws Exception {
    MutablePropertySources sources = new MutablePropertySources();
    sources.addFirst(new MapPropertySource("overrides", overrides));
    for (PropertySource<?> yaml :
        new YamlPropertySourceLoader()
            .load("application.yml", new ClassPathResource("application.yml"))) {
      sources.addLast(yaml);
    }
    // The placeholders (${LLM_API_KEY:...}) resolve to their defaults here.
    return new Binder(
            ConfigurationPropertySources.from(sources),
            new org.springframework.boot.context.properties.bind
                .PropertySourcesPlaceholdersResolver(sources))
        .bind("llm", LlmProperties.class)
        .get();
  }

  @Test
  void theWorstCaseOfACallIsEveryPromptTokenUncachedAndEveryOutputTokenUsed() throws Exception {
    LlmProperties properties = bind(Map.of());
    // qwen4: 0.057 in, 0.339 out per 1M. 10,000 characters: 64 + 5,000 + 1 prompt tokens.
    BigDecimal sql = properties.worstCaseCostUsd("qwen4-35b-a3b", 10_000, LlmClient.Mode.SQL);
    assertThat(sql)
        .isEqualByComparingTo(
            new BigDecimal("0.057")
                .multiply(BigDecimal.valueOf(5_065))
                .add(new BigDecimal("0.339").multiply(BigDecimal.valueOf(1024)))
                .divide(BigDecimal.valueOf(1_000_000)));
    assertThat(properties.worstCaseCostUsd("qwen4-35b-a3b", 10_000, LlmClient.Mode.ANSWER))
        .isGreaterThan(sql);
    // The chain: each model may be tried in turn.
    assertThat(properties.worstCaseCostUsd(10_000, LlmClient.Mode.SQL))
        .isEqualByComparingTo(
            sql.add(properties.worstCaseCostUsd("qwen3-7-flash", 10_000, LlmClient.Mode.SQL))
                .add(properties.worstCaseCostUsd("glm-4-7-flash", 10_000, LlmClient.Mode.SQL)));
    // A model alone (the evals): its own worst case only.
    LlmProperties alone = properties.withModel("qwen3-7-flash", properties.thinking()).alone();
    assertThat(alone.modelChain()).containsExactly("qwen3-7-flash");
    assertThat(alone.worstCaseCostUsd(10_000, LlmClient.Mode.SQL))
        .isEqualByComparingTo(
            properties.worstCaseCostUsd("qwen3-7-flash", 10_000, LlmClient.Mode.SQL));
  }

  @Test
  void bindsTheFiveModelsAndTheLimits() throws Exception {
    LlmProperties properties = bind(Map.of());

    assertThat(properties.models())
        .containsOnlyKeys(
            "qwen3-7-flash",
            "gemma-4-26b-a4b",
            "qwen4-35b-a3b",
            "qwen3-6-35b-a3b",
            "glm-4-7-flash");
    assertThat(properties.model()).isEqualTo("qwen4-35b-a3b");
    assertThat(properties.thinking()).isEqualTo(Thinking.OFF);
    assertThat(properties.baseUrl()).isEqualTo("https://api.empiriolabs.ai");
    assertThat(properties.dailyBudgetUsd()).isEqualByComparingTo("0.11");
    assertThat(properties.questionTimeout()).isEqualTo(Duration.ofSeconds(60));
    assertThat(properties.maxSqlAttempts()).isEqualTo(3);
    assertThat(properties.maxLlmCalls()).isEqualTo(4);
    assertThat(properties.profile().structuredOutput()).isEqualTo(StructuredOutput.JSON_SCHEMA);
    assertThat(properties.profile().inputPrice()).isEqualByComparingTo("0.057");
    assertThat(properties.models().get("glm-4-7-flash").structuredOutput())
        .isEqualTo(StructuredOutput.JSON_OBJECT);
    assertThat(properties.models().get("qwen3-6-35b-a3b").thinkingLimit())
        .isEqualTo(ThinkingLimit.EFFORT);
  }

  @Test
  void theModelAndReasoningComeFromTheCommandLine() throws Exception {
    LlmProperties properties = bind(Map.of("llm.model", "glm-4-7-flash", "llm.thinking", "on"));

    assertThat(properties.model()).isEqualTo("glm-4-7-flash");
    assertThat(properties.thinking()).isEqualTo(Thinking.ON);
    assertThat(properties.profile().outputPrice()).isEqualByComparingTo(BigDecimal.ZERO);
  }

  @Test
  void theAppTriesQwen4ThenQwen37ThenGlm() throws Exception {
    LlmProperties properties = bind(Map.of());

    assertThat(properties.modelPriority())
        .containsExactly("qwen4-35b-a3b", "qwen3-7-flash", "glm-4-7-flash");
    assertThat(properties.modelChain()).isEqualTo(properties.modelPriority());
  }

  @Test
  void theModelOfTheCommandLineGoesFirstAndTheRestKeepTheirOrder() throws Exception {
    LlmProperties properties = bind(Map.of("llm.model", "glm-4-7-flash"));

    assertThat(properties.modelChain())
        .containsExactly("glm-4-7-flash", "qwen4-35b-a3b", "qwen3-7-flash");
  }

  @Test
  void thePriorityComesFromOneVariableWithoutBlanksOrRepeats() throws Exception {
    LlmProperties properties =
        bind(Map.of("llm.model-priority", " qwen3-7-flash , ,glm-4-7-flash,qwen3-7-flash"));

    assertThat(properties.model()).isEqualTo("qwen3-7-flash");
    assertThat(properties.modelChain()).containsExactly("qwen3-7-flash", "glm-4-7-flash");
  }

  @Test
  void aPriorityModelWithoutAProfileFailsAtStartup() {
    assertThatThrownBy(() -> bind(Map.of("llm.model-priority", "qwen4-35b-a3b,gpt-9")))
        .rootCause()
        .hasMessageContaining("llm.model-priority gpt-9")
        .hasMessageContaining("no profile");
    assertThatThrownBy(() -> bind(Map.of("llm.model-priority", "")))
        .rootCause()
        .hasMessageContaining("must name a model");
  }

  @Test
  void aModelWithoutAProfileFailsAtStartup() {
    assertThatThrownBy(() -> bind(Map.of("llm.model", "glm-5-3-flash")))
        .rootCause()
        .hasMessageContaining("glm-5-3-flash")
        .hasMessageContaining("no profile");
  }

  @Test
  void anEmptyKeyMeansNotConfigured() throws Exception {
    assertThat(bind(Map.of("llm.api-key", "  ")).configured()).isFalse();
    assertThat(bind(Map.of("llm.api-key", "sk-x")).configured()).isTrue();
  }
}
