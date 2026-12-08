package com.cblolanalista.ingest;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

/**
 * Riot's Data Dragon CDN (static champion/item/rune data per patch). A plain CDN without rate
 * limits, so no pacing.
 */
public final class DataDragonClient {

  private final HttpClient http;
  private final URI baseUrl;
  private final ObjectMapper json;

  public DataDragonClient(HttpClient http, URI baseUrl, ObjectMapper json) {
    this.http = http;
    this.baseUrl = baseUrl;
    this.json = json;
  }

  /** All Data Dragon versions, newest first (e.g. {@code 15.24.1}). */
  public List<String> versions() {
    try {
      List<String> versions = new ArrayList<>();
      for (JsonNode version : json.readTree(get("/api/versions.json"))) {
        versions.add(version.asText());
      }
      return versions;
    } catch (IOException e) {
      throw new UncheckedIOException("Unreadable Data Dragon versions list", e);
    }
  }

  /** A data file such as {@code champion.json} for one version and language. */
  public String dataFile(String version, String language, String file) {
    return get("/cdn/%s/data/%s/%s".formatted(version, language, file));
  }

  private String get(String path) {
    HttpRequest request =
        HttpRequest.newBuilder(baseUrl.resolve(path)).timeout(Duration.ofSeconds(60)).build();
    try {
      HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
      if (response.statusCode() != 200) {
        throw new IllegalStateException(
            "Data Dragon returned HTTP %d for %s".formatted(response.statusCode(), path));
      }
      return response.body();
    } catch (IOException e) {
      throw new UncheckedIOException("Data Dragon request failed: " + path, e);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("Interrupted while downloading " + path, e);
    }
  }
}
