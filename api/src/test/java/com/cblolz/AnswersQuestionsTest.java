package com.cblolz;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Properties;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.config.YamlPropertiesFactoryBean;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.io.ClassPathResource;

/** The data-only commands turn off the beans that answer questions; every other run keeps them. */
class AnswersQuestionsTest {

  @Configuration(proxyBeanMethods = false)
  @AnswersQuestions
  static class Answering {
    @Bean
    String answering() {
      return "yes";
    }
  }

  private final ApplicationContextRunner runner =
      new ApplicationContextRunner().withUserConfiguration(Answering.class);

  @Test
  void onByDefaultOffWhenARunSaysSo() {
    runner.run(context -> assertThat(context).hasBean("answering"));
    runner
        .withPropertyValues("cblolz.answers-questions=false")
        .run(context -> assertThat(context).doesNotHaveBean("answering"));
  }

  @Test
  void ingestAndTransformSayTheyDoNotAnswerQuestionsAndTheOthersDoNot() {
    for (String profile : new String[] {"ingest", "transform"}) {
      assertThat(profile(profile).getProperty("cblolz.answers-questions"))
          .as(profile)
          .isEqualTo("false");
    }
    for (String profile : new String[] {"ask", "eval"}) {
      assertThat(profile(profile).getProperty("cblolz.answers-questions")).as(profile).isNull();
    }
  }

  private static Properties profile(String name) {
    YamlPropertiesFactoryBean yaml = new YamlPropertiesFactoryBean();
    yaml.setResources(new ClassPathResource("application-" + name + ".yml"));
    return yaml.getObject();
  }
}
