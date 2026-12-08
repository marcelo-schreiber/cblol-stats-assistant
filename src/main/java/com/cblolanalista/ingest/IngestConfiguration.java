package com.cblolanalista.ingest;

import com.cblolanalista.leaguepedia.LeaguepediaClient;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.http.HttpClient;
import java.time.Clock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;

/**
 * Wiring for the raw ingestion, active only with the {@code ingest} profile:
 *
 * <pre>./mvnw spring-boot:run -Dspring-boot.run.profiles=ingest</pre>
 *
 * The profile turns the web server off, so the process exits when the run ends.
 */
@Configuration(proxyBeanMethods = false)
@Profile("ingest")
@EnableConfigurationProperties(IngestProperties.class)
class IngestConfiguration {

  private static final Logger log = LoggerFactory.getLogger(IngestConfiguration.class);

  @Bean
  RawIngestor rawIngestor(
      LeaguepediaClient leaguepedia, IngestProperties properties, ObjectMapper json) {
    DataDragonClient dataDragon =
        new DataDragonClient(
            HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NORMAL).build(),
            properties.ddragonUrl(),
            json);
    return new RawIngestor(leaguepedia, dataDragon, json, properties, Clock.systemUTC());
  }

  @Bean
  ApplicationRunner ingestRunner(RawIngestor ingestor) {
    return args -> {
      RawIngestor.Report report = ingestor.run();
      if (!report.missingPages().isEmpty() || !report.unmatchedGameVersions().isEmpty()) {
        log.warn(
            "Finished with gaps: missing pages {}, game versions without Data Dragon {}",
            report.missingPages(),
            report.unmatchedGameVersions());
      }
    };
  }
}
