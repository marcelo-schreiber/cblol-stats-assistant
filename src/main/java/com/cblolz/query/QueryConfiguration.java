package com.cblolz.query;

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

  @Bean(destroyMethod = "close")
  SafeQueryExecutor safeQueryExecutor(QueryProperties properties) {
    return new SafeQueryExecutor(properties);
  }

  /** Starts the worker in the background once the app is up (it takes a JVM start). */
  @Bean
  ApplicationRunner queryWorkerWarmUp(SafeQueryExecutor executor, QueryProperties properties) {
    return args -> {
      if (properties.worker().eagerStart()) {
        Thread.ofVirtual().name("query-worker-warm-up").start(executor::warmUp);
      }
    };
  }
}
