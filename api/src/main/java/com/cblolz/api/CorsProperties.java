package com.cblolz.api;

import java.net.URI;
import java.util.List;
import java.util.regex.Pattern;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Origins that may call the API from a browser, under {@code api.cors} in application.yml: the
 * front-end's site (Netlify, later its own domain). Each one exact, with scheme and host and no
 * path; never {@code *}. An empty list refuses every cross-origin request.
 *
 * @param allowedOrigins e.g. {@code https://cblolz.netlify.app}
 */
@ConfigurationProperties(prefix = "api.cors")
public record CorsProperties(List<String> allowedOrigins) {

  private static final Pattern ORIGIN =
      Pattern.compile("https://[a-z0-9.-]+|http://localhost(:[0-9]{1,5})?");

  public CorsProperties {
    allowedOrigins =
        allowedOrigins == null
            ? List.of()
            : allowedOrigins.stream().map(String::strip).filter(s -> !s.isEmpty()).toList();
    for (String origin : allowedOrigins) {
      if (!ORIGIN.matcher(origin).matches() || URI.create(origin).getHost() == null) {
        throw new IllegalArgumentException(
            "api.cors.allowed-origins: '%s' is not an https origin (scheme://host, no path, no *)"
                .formatted(origin));
      }
    }
  }
}
