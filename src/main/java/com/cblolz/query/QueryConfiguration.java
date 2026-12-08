package com.cblolz.query;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;

/** The safe SQL executor for the web app (not for the ingest and transform command-line runs). */
@Configuration(proxyBeanMethods = false)
@Profile("!ingest & !transform")
@EnableConfigurationProperties(QueryProperties.class)
class QueryConfiguration {

  @Bean(destroyMethod = "close")
  ReadOnlyDatabase readOnlyDatabase(QueryProperties properties) {
    return new ReadOnlyDatabase(properties);
  }

  @Bean
  SafeQueryExecutor safeQueryExecutor(
      ReadOnlyDatabase database, ObjectMapper json, QueryProperties properties) {
    return new SafeQueryExecutor(
        database, new SqlValidator(json, properties.maxSqlLength()), properties);
  }
}
