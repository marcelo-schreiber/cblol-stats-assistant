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

  private static LlmProperties bind(Map<String, Object> overrides) throws Exception {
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
