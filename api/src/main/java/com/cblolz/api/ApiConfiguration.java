package com.cblolz.api;

import com.cblolz.analyst.DailyBudget;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.core.Ordered;
import org.springframework.web.filter.CorsFilter;

/** The public API of the web app: CORS, rate limit and body size limit for {@code /api/*}. */
@Configuration(proxyBeanMethods = false)
@Profile("!ingest & !transform")
@EnableConfigurationProperties({ApiProperties.class, CorsProperties.class})
class ApiConfiguration {

  @Bean(destroyMethod = "close")
  ApiMetrics apiMetrics(DailyBudget budget) {
    return new ApiMetrics(budget);
  }

  @Bean
  RateLimiter rateLimiter(ApiProperties properties) {
    return new RateLimiter(properties);
  }

  /** First of all filters: every answer of the API, refusals included, carries the CORS headers. */
  @Bean
  FilterRegistrationBean<CorsFilter> apiCorsFilter(CorsProperties properties, ObjectMapper json) {
    FilterRegistrationBean<CorsFilter> registration =
        new FilterRegistrationBean<>(ApiCors.filter(properties, json));
    registration.addUrlPatterns("/api/*");
    registration.setOrder(Ordered.HIGHEST_PRECEDENCE);
    return registration;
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
