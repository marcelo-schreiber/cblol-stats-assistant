package com.cblolz.query;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;

/**
 * The safe SQL executor for the web app (not for the ingest and transform command-line runs).
 * DuckDB never loads in the app's own process: only in the worker process.
 */
@Configuration(proxyBeanMethods = false)
@Profile("!ingest & !transform")
@EnableConfigurationProperties(QueryProperties.class)
class QueryConfiguration {

  private static final Logger log = LoggerFactory.getLogger(QueryConfiguration.class);

  @Bean(destroyMethod = "close")
  SafeQueryExecutor safeQueryExecutor(QueryProperties properties) {
    return new SafeQueryExecutor(properties);
  }

  /** Starts the worker in the background once the app is up (it takes a JVM start). */
  @Bean
  ApplicationRunner queryWorkerWarmUp(SafeQueryExecutor executor, QueryProperties properties) {
    return args -> {
      log.info("Process environment: {}", ProcessEnvironment.describe());
      if (properties.worker().eagerStart()) {
        Thread.ofVirtual().name("query-worker-warm-up").start(executor::warmUp);
      }
    };
  }
}
