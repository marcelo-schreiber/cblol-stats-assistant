package com.cblolz.leaguepedia;

import com.cblolz.Sleeper;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.CookieManager;
import java.net.http.HttpClient;
import java.time.Duration;
import java.time.InstantSource;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(LeaguepediaProperties.class)
class LeaguepediaConfiguration {

  @Bean
  MediaWikiApi mediaWikiApi(LeaguepediaProperties properties, ObjectMapper json) {
    HttpClient http =
        HttpClient.newBuilder()
            // Holds the login session cookie.
            .cookieHandler(new CookieManager())
            .followRedirects(HttpClient.Redirect.NORMAL)
            .connectTimeout(Duration.ofSeconds(20))
            .build();
    return new MediaWikiApi(properties, http, json, InstantSource.system(), Sleeper.system());
  }

  @Bean
  LeaguepediaClient leaguepediaClient(
      MediaWikiApi api, LeaguepediaProperties properties, ObjectMapper json) {
    return new LeaguepediaClient(api, new DiskCache(properties.cacheDir()), json, properties);
  }
}
