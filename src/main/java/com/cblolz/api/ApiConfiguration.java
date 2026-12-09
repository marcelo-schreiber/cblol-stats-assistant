package com.cblolz.api;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;

/** The public API of the web app: rate limit and body size limit for {@code /api/*}. */
@Configuration(proxyBeanMethods = false)
@Profile("!ingest & !transform")
@EnableConfigurationProperties(ApiProperties.class)
class ApiConfiguration {

  @Bean
  RateLimiter rateLimiter(ApiProperties properties) {
    return new RateLimiter(properties);
  }

  @Bean
  FilterRegistrationBean<BodySizeFilter> bodySizeFilter(
      ApiProperties properties, ObjectMapper json) {
    FilterRegistrationBean<BodySizeFilter> registration =
        new FilterRegistrationBean<>(new BodySizeFilter(properties.maxBodyBytes(), json));
    registration.addUrlPatterns("/api/*");
    return registration;
  }
}
