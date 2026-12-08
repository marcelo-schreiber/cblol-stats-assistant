package com.cblolanalista.transform;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;

/**
 * Builds the database from the raw snapshot, active only with the {@code transform} profile:
 *
 * <pre>./mvnw spring-boot:run -Dspring-boot.run.profiles=transform</pre>
 */
@Configuration(proxyBeanMethods = false)
@Profile("transform")
@EnableConfigurationProperties(TransformProperties.class)
class TransformConfiguration {

  @Bean
  Transformer transformer(ObjectMapper json, TransformProperties properties) {
    return new Transformer(json, properties);
  }

  @Bean
  ApplicationRunner transformRunner(Transformer transformer) {
    return args -> transformer.run();
  }
}
