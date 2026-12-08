package com.cblolanalista.leaguepedia;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;

/**
 * Leaguepedia data access with a disk cache in front of {@link MediaWikiApi}.
 *
 * <ul>
 *   <li>{@link #cargoQuery}: Cargo tables, paginated by offset; cached per page of results.
 *   <li>{@link #fetchPages}: raw wiki page contents (e.g. {@code V5 data:...} match JSONs), several
 *       titles per request; cached per title.
 * </ul>
 *
 * A repeated run reads everything from the cache and makes no requests.
 */
public final class LeaguepediaClient {

  private final MediaWikiApi api;
  private final DiskCache cache;
  private final ObjectMapper json;
  private final int cargoPageSize;
  private final int pageBatchSize;

  public LeaguepediaClient(
      MediaWikiApi api, DiskCache cache, ObjectMapper json, LeaguepediaProperties properties) {
    this.api = api;
    this.cache = cache;
    this.json = json;
    this.cargoPageSize = properties.cargoPageSize();
    this.pageBatchSize = properties.pageBatchSize();
  }

  /**
   * Runs a Cargo query and returns every row, following pages until a short page.
   *
   * <p>Keys are the field names as Cargo returns them: underscores in aliases become spaces (for
   * example {@code DateTime_UTC} comes back as {@code DateTime UTC}). Values are strings.
   */
  public List<Map<String, String>> cargoQuery(CargoQuery query) {
    List<Map<String, String>> rows = new ArrayList<>();
    for (int offset = 0; ; offset += cargoPageSize) {
      if (offset > 0 && query.orderBy() == null) {
        throw new IllegalStateException(
            "Cargo query on '%s' has more than one page; add an order_by so pagination is stable"
                .formatted(query.tables()));
      }
      JsonNode page = cachedGet(query.toParams(cargoPageSize, offset));
      JsonNode results = page.path("cargoquery");
      for (JsonNode result : results) {
        rows.add(toRow(result.path("title")));
      }
      if (results.size() < cargoPageSize) {
        return rows;
      }
    }
  }

  /**
   * Returns the current content of each existing page, keyed by the title as requested. Pages that
   * do not exist are left out.
   */
  public Map<String, String> fetchPages(Collection<String> titles) {
    Map<String, String> contents = new LinkedHashMap<>();
    List<String> pending = new ArrayList<>();
    for (String title : new LinkedHashSet<>(titles)) {
      cache
          .get(pageKey(title))
          .ifPresentOrElse(content -> contents.put(title, content), () -> pending.add(title));
    }
    for (int i = 0; i < pending.size(); i += pageBatchSize) {
      fetchBatch(pending.subList(i, Math.min(i + pageBatchSize, pending.size())), contents);
    }
    return contents;
  }

  private void fetchBatch(List<String> titles, Map<String, String> contents) {
    Map<String, String> params = new LinkedHashMap<>();
    params.put("action", "query");
    params.put("prop", "revisions");
    params.put("rvprop", "content");
    params.put("rvslots", "main");
    params.put("titles", String.join("|", titles));
    Map<String, String> requestedTitle = new HashMap<>();
    titles.forEach(title -> requestedTitle.put(title, title));
    while (true) {
      JsonNode body = api.get(params);
      JsonNode query = body.path("query");
      for (JsonNode normalized : query.path("normalized")) {
        requestedTitle.put(normalized.path("to").asText(), normalized.path("from").asText());
      }
      for (JsonNode page : query.path("pages")) {
        // Missing pages have no revisions; so do pages cut from a response that hit the size cap,
        // which come back through "continue".
        String content =
            page.path("revisions").path(0).path("slots").path("main").path("*").textValue();
        if (content != null) {
          String title = page.path("title").asText();
          String requested = requestedTitle.getOrDefault(title, title);
          contents.put(requested, content);
          cache.put(pageKey(requested), content);
        }
      }
      JsonNode next = body.path("continue");
      if (next.isMissingNode()) {
        return;
      }
      next.properties().forEach(entry -> params.put(entry.getKey(), entry.getValue().asText()));
    }
  }

  private JsonNode cachedGet(Map<String, String> params) {
    String key = "cargo?" + MediaWikiApi.formEncode(new TreeMap<>(params));
    Optional<JsonNode> cached = cache.get(key).flatMap(this::parse);
    if (cached.isPresent()) {
      return cached.get();
    }
    JsonNode body = api.get(params);
    cache.put(key, body.toString());
    return body;
  }

  private Optional<JsonNode> parse(String text) {
    try {
      return Optional.of(json.readTree(text));
    } catch (JsonProcessingException e) {
      return Optional.empty();
    }
  }

  private static Map<String, String> toRow(JsonNode fields) {
    Map<String, String> row = new LinkedHashMap<>();
    fields
        .properties()
        .forEach(entry ->
            row.put(entry.getKey(), entry.getValue().isNull() ? null : entry.getValue().asText()));
    return row;
  }

  private static String pageKey(String title) {
    return "page:" + title;
  }
}
