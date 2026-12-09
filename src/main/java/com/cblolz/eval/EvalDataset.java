package com.cblolz.eval;

import com.cblolz.eval.EvalItem.Category;
import com.cblolz.eval.EvalItem.Coded;
import com.cblolz.eval.EvalItem.Expectation;
import com.cblolz.eval.EvalItem.Subset;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;

/**
 * Reads evals/dataset.yaml and rejects anything malformed: unknown fields, missing or repeated ids,
 * unknown codes, a reference query where none belongs or none where one is needed.
 */
public final class EvalDataset {

  private static final Set<String> FIELDS =
      Set.of(
          "id",
          "conjunto",
          "pergunta",
          "categoria",
          "espera",
          "sql_referencia",
          "ordem_importa",
          "conferido",
          "nao_deve_conter",
          "notas");

  private static final Pattern ID = Pattern.compile("[a-z0-9]+(-[a-z0-9]+)*");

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
    Object root = new Yaml(new SafeConstructor(new LoaderOptions())).load(yaml);
    if (!(root instanceof List<?> entries) || entries.isEmpty()) {
      throw new IllegalArgumentException("The dataset must be a non-empty list of items");
    }
    List<EvalItem> items = new ArrayList<>();
    Set<String> ids = new HashSet<>();
    for (Object entry : entries) {
      if (!(entry instanceof Map<?, ?> fields)) {
        throw new IllegalArgumentException("Every item must be a map, found: " + entry);
      }
      EvalItem item = item(fields);
      if (!ids.add(item.id())) {
        throw new IllegalArgumentException("Duplicate id " + item.id());
      }
      items.add(item);
    }
    return List.copyOf(items);
  }

  private static EvalItem item(Map<?, ?> fields) {
    String id = text(fields, "id", "?");
    if (id == null || !ID.matcher(id).matches()) {
      throw new IllegalArgumentException("Item id must be kebab-case: " + fields.get("id"));
    }
    for (Object key : fields.keySet()) {
      if (!FIELDS.contains(String.valueOf(key))) {
        throw fail(id, "unknown field " + key);
      }
    }
    String question = text(fields, "pergunta", id);
    if (question == null || question.isBlank()) {
      throw fail(id, "pergunta is required");
    }
    Subset subset = code(Subset.class, fields, "conjunto", id, null);
    Category category = code(Category.class, fields, "categoria", id, null);
    Expectation expectation = code(Expectation.class, fields, "espera", id, Expectation.DATA);
    String referenceSql = text(fields, "sql_referencia", id);
    boolean needsReference = expectation == Expectation.DATA || expectation == Expectation.NO_DATA;
    if (needsReference && (referenceSql == null || referenceSql.isBlank())) {
      throw fail(id, "sql_referencia is required for espera " + expectation.code());
    }
    if (!needsReference && referenceSql != null) {
      throw fail(id, "no sql_referencia for espera " + expectation.code());
    }
    List<String> forbidden = new ArrayList<>();
    Object listed = fields.get("nao_deve_conter");
    if (listed != null) {
      if (!(listed instanceof List<?> values)) {
        throw fail(id, "nao_deve_conter must be a list of texts");
      }
      for (Object value : values) {
        if (!(value instanceof String text) || text.isEmpty()) {
          throw fail(id, "nao_deve_conter must be a list of texts");
        }
        forbidden.add(text);
      }
    }
    return new EvalItem(
        id,
        subset,
        category,
        question.strip(),
        expectation,
        referenceSql == null ? null : referenceSql.strip(),
        flag(fields, "ordem_importa", id),
        flag(fields, "conferido", id),
        forbidden);
  }

  private static <E extends Enum<E> & Coded> E code(
      Class<E> type, Map<?, ?> fields, String field, String id, E fallback) {
    String code = text(fields, field, id);
    if (code == null && fallback != null) {
      return fallback;
    }
    E value = EvalItem.Coded.of(type, code);
    if (value == null) {
      throw fail(id, field + " must be one of " + EvalItem.Coded.codes(type) + ", found: " + code);
    }
    return value;
  }

  private static String text(Map<?, ?> fields, String field, String id) {
    Object value = fields.get(field);
    if (value != null && !(value instanceof String)) {
      throw fail(id, field + " must be a text");
    }
    return (String) value;
  }

  private static boolean flag(Map<?, ?> fields, String field, String id) {
    Object value = fields.get(field);
    if (value == null) {
      return false;
    }
    if (!(value instanceof Boolean flag)) {
      throw fail(id, field + " must be true or false");
    }
    return flag;
  }

  private static IllegalArgumentException fail(String id, String problem) {
    return new IllegalArgumentException("Item " + id + ": " + problem);
  }
}
