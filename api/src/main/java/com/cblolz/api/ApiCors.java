package com.cblolz.api;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.time.Duration;
import java.util.List;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.server.ServerHttpResponse;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.DefaultCorsProcessor;
import org.springframework.web.cors.UrlBasedCorsConfigurationSource;
import org.springframework.web.filter.CorsFilter;

/**
 * CORS for {@code /api/*}, as a servlet filter ahead of every other one, so that every answer of
 * the API (413 and 404 included) carries the headers the browser needs to read it. Only the
 * configured origins, GET and POST, the Content-Type header and no credentials; Retry-After is
 * exposed so the site can wait as long as the API asks. A request from any other origin is refused
 * with 403 in the API's format and never reaches the controllers: another site cannot spend the LLM
 * budget through its visitors' browsers. Requests without an Origin (curl, the same origin) pass
 * untouched.
 */
final class ApiCors {

  static final String FORBIDDEN_MESSAGE = "Esta origem não pode chamar a API.";

  private ApiCors() {}

  static CorsFilter filter(CorsProperties properties, ObjectMapper json) {
    CorsConfiguration config = new CorsConfiguration();
    config.setAllowedOrigins(properties.allowedOrigins());
    config.setAllowedMethods(List.of(HttpMethod.GET.name(), HttpMethod.POST.name()));
    config.setAllowedHeaders(List.of(HttpHeaders.CONTENT_TYPE));
    config.setExposedHeaders(List.of(HttpHeaders.RETRY_AFTER));
    config.setAllowCredentials(false);
    config.setMaxAge(Duration.ofHours(1));

    UrlBasedCorsConfigurationSource source = new UrlBasedCorsConfigurationSource();
    source.registerCorsConfiguration("/api/**", config);
    CorsFilter filter = new CorsFilter(source);
    filter.setCorsProcessor(new JsonRefusal(json));
    return filter;
  }

  /** Spring's checks, with the refusal as an {@link ApiError} instead of a plain-text body. */
  private static final class JsonRefusal extends DefaultCorsProcessor {

    private final ObjectMapper json;

    JsonRefusal(ObjectMapper json) {
      this.json = json;
    }

    @Override
    protected void rejectRequest(ServerHttpResponse response) throws IOException {
      response.setStatusCode(HttpStatus.FORBIDDEN);
      response.getHeaders().setContentType(MediaType.APPLICATION_JSON);
      byte[] body = json.writeValueAsBytes(new ApiError("ORIGIN_NOT_ALLOWED", FORBIDDEN_MESSAGE));
      response.getBody().write(body);
      response.flush();
    }
  }
}
