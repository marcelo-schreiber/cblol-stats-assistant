package com.cblolz.eval;

import com.cblolz.eval.EvalItem.Category;
import com.cblolz.eval.EvalItem.Coded;
import com.cblolz.eval.EvalItem.Expectation;
import com.cblolz.eval.EvalItem.Subset;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.core.JsonLocation;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonMappingException;
import com.fasterxml.jackson.databind.MapperFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.cfg.CoercionAction;
import com.fasterxml.jackson.databind.cfg.CoercionInputShape;
import com.fasterxml.jackson.dataformat.yaml.YAMLMapper;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Reads evals/dataset.yaml and rejects anything malformed: unknown fields and wrong types (by
 * Jackson, with the line and column), missing or repeated ids, unknown codes, a reference query
 * where none belongs or none where one is needed.
 */
public final class EvalDataset {

  /**
   * Strict: no unknown field, and no scalar turned into another type (1 into "1", "sim" into a
   * flag).
   */
  private static final ObjectMapper YAML =
      YAMLMapper.builder()
          .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
          .disable(MapperFeature.ALLOW_COERCION_OF_SCALARS)
          .withCoercionConfigDefaults(config ->
              config
                  .setCoercion(CoercionInputShape.Integer, CoercionAction.Fail)
                  .setCoercion(CoercionInputShape.Float, CoercionAction.Fail)
                  .setCoercion(CoercionInputShape.Boolean, CoercionAction.Fail))
          .build();

  private static final Pattern ID = Pattern.compile("[a-z0-9]+(-[a-z0-9]+)*");

  /** One item as written in the file, before the rules between fields are checked. */
  private record RawItem(
      @JsonProperty("id") String id,
      @JsonProperty("conjunto") String subset,
      @JsonProperty("pergunta") String question,
      @JsonProperty("categoria") String category,
      @JsonProperty("espera") String expectation,
      @JsonProperty("sql_referencia") String referenceSql,
      @JsonProperty("ordem_importa") Boolean orderMatters,
      @JsonProperty("conferido") Boolean verified,
      @JsonProperty("nao_deve_conter") List<String> forbidden,
      @JsonProperty("notas") String notes) {}

  private EvalDataset() {}

  /**
   * @throws IllegalArgumentException naming the item and what is wrong with it
   */
  public static List<EvalItem> load(Path file) throws IOException {
    return parse(Files.readString(file));
  }

  /**
   * @throws IllegalArgumentException naming the item and what is wrong with it
   */
  static List<EvalItem> parse(String yaml) {
    List<RawItem> entries;
    try {
      entries = YAML.readValue(yaml, new TypeReference<List<RawItem>>() {});
    } catch (JsonProcessingException e) {
      throw new IllegalArgumentException(
          "Malformed dataset" + where(e) + ": " + e.getOriginalMessage(), e);
    }
    if (entries == null || entries.isEmpty()) {
      throw new IllegalArgumentException("The dataset must be a non-empty list of items");
    }
    List<EvalItem> items = new ArrayList<>();
    Set<String> ids = new HashSet<>();
    for (RawItem entry : entries) {
      if (entry == null) {
        throw new IllegalArgumentException("Every item must be a map, found an empty one");
      }
      EvalItem item = item(entry);
      if (!ids.add(item.id())) {
        throw new IllegalArgumentException("Duplicate id " + item.id());
      }
      items.add(item);
    }
    return List.copyOf(items);
  }

  private static EvalItem item(RawItem raw) {
    String id = raw.id();
    if (id == null || !ID.matcher(id).matches()) {
      throw new IllegalArgumentException("Item id must be kebab-case: " + id);
    }
    if (raw.question() == null || raw.question().isBlank()) {
      throw fail(id, "pergunta is required");
    }
    Subset subset = code(Subset.class, raw.subset(), "conjunto", id, null);
    Category category = code(Category.class, raw.category(), "categoria", id, null);
    Expectation expectation =
        code(Expectation.class, raw.expectation(), "espera", id, Expectation.DATA);
    String referenceSql = raw.referenceSql();
    boolean needsReference = expectation == Expectation.DATA || expectation == Expectation.NO_DATA;
    if (needsReference && (referenceSql == null || referenceSql.isBlank())) {
      throw fail(id, "sql_referencia is required for espera " + expectation.code());
    }
    if (!needsReference && referenceSql != null) {
      throw fail(id, "no sql_referencia for espera " + expectation.code());
    }
    List<String> forbidden = raw.forbidden() == null ? List.of() : raw.forbidden();
    if (forbidden.stream().anyMatch(text -> text == null || text.isEmpty())) {
      throw fail(id, "nao_deve_conter must be a list of texts");
    }
    return new EvalItem(
        id,
        subset,
        category,
        raw.question().strip(),
        expectation,
        referenceSql == null ? null : referenceSql.strip(),
        Boolean.TRUE.equals(raw.orderMatters()),
        Boolean.TRUE.equals(raw.verified()),
        forbidden);
  }

  private static <E extends Enum<E> & Coded> E code(
      Class<E> type, String code, String field, String id, E fallback) {
    if (code == null && fallback != null) {
      return fallback;
    }
    E value = Coded.of(type, code);
    if (value == null) {
      throw fail(id, field + " must be one of " + Coded.codes(type) + ", found: " + code);
    }
    return value;
  }

  /** Line, column and field path ({@code [3].nao_deve_conter[0]}) of a Jackson error. */
  private static String where(JsonProcessingException e) {
    List<String> parts = new ArrayList<>();
    JsonLocation at = e.getLocation();
    if (at != null) {
      parts.add("line " + at.getLineNr() + ", column " + at.getColumnNr());
    }
    if (e instanceof JsonMappingException mapping && !mapping.getPath().isEmpty()) {
      StringBuilder path = new StringBuilder();
      for (JsonMappingException.Reference ref : mapping.getPath()) {
        if (ref.getFieldName() != null) {
          path.append('.').append(ref.getFieldName());
        } else {
          path.append('[').append(ref.getIndex()).append(']');
        }
      }
      parts.add("at " + path);
    }
    return parts.isEmpty() ? "" : " (" + String.join(", ", parts) + ")";
  }

  private static IllegalArgumentException fail(String id, String problem) {
    return new IllegalArgumentException("Item " + id + ": " + problem);
  }
}
