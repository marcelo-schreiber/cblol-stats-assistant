package com.cblolz.query;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.StreamReadConstraints;
import com.fasterxml.jackson.core.exc.StreamConstraintsException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Decides whether generated SQL may run, using DuckDB's own parser ({@code json_serialize_sql}),
 * not regular expressions. Accepted: exactly one SELECT (UNION and non-recursive, non-inlined CTEs
 * included) that reads only the schema's tables, calls only the functions in {@link
 * #ALLOWED_FUNCTIONS}, uses no table function besides {@code unnest}, and whose parse tree is at
 * most {@code maxDepth} levels deep. The result is the canonical SQL regenerated from the parse
 * tree ({@code json_deserialize_sql}): no comments, normalized, and exactly what was checked.
 */
public final class SqlValidator {

  private static final Set<String> TOP_NODES = Set.of("SELECT_NODE", "SET_OPERATION_NODE");

  /**
   * What a FROM may hold. Anything else is refused, notably SHOW_REF: SHOW, DESCRIBE and SUMMARIZE
   * parse as a SELECT over it, and it reads the catalog without any table check (RT-009).
   */
  private static final Set<String> ALLOWED_TABLE_REFS =
      Set.of("BASE_TABLE", "SUBQUERY", "JOIN", "TABLE_FUNCTION", "EMPTY", "EXPRESSION_LIST");

  /**
   * Expression nodes a query may hold, by their {@code class} and the {@code type}s allowed for it.
   * An allowlist, like the FROM and function checks: a node of any other class or type (a {@code ?}
   * parameter, COLLATE, or a kind a new DuckDB version adds, which nothing here has checked) is
   * refused instead of passing unseen. FUNCTION and WINDOW nodes are also checked by function name,
   * and every node's children are walked whatever its class.
   */
  static final Map<String, Set<String>> ALLOWED_EXPRESSIONS =
      Map.ofEntries(
          Map.entry("COLUMN_REF", Set.of("COLUMN_REF")),
          Map.entry("CONSTANT", Set.of("VALUE_CONSTANT")),
          Map.entry(
              "COMPARISON",
              Set.of(
                  "COMPARE_EQUAL",
                  "COMPARE_NOTEQUAL",
                  "COMPARE_LESSTHAN",
                  "COMPARE_GREATERTHAN",
                  "COMPARE_LESSTHANOREQUALTO",
                  "COMPARE_GREATERTHANOREQUALTO",
                  "COMPARE_DISTINCT_FROM",
                  "COMPARE_NOT_DISTINCT_FROM")),
          Map.entry("CONJUNCTION", Set.of("CONJUNCTION_AND", "CONJUNCTION_OR")),
          Map.entry("BETWEEN", Set.of("COMPARE_BETWEEN", "COMPARE_NOT_BETWEEN")),
          Map.entry("CASE", Set.of("CASE_EXPR")),
          Map.entry("CAST", Set.of("OPERATOR_CAST")),
          Map.entry(
              "OPERATOR",
              Set.of(
                  "OPERATOR_NOT",
                  "OPERATOR_IS_NULL",
                  "OPERATOR_IS_NOT_NULL",
                  "OPERATOR_COALESCE",
                  "OPERATOR_TRY",
                  "OPERATOR_UNPACK",
                  "COMPARE_IN",
                  "COMPARE_NOT_IN",
                  "ARRAY_EXTRACT",
                  "ARRAY_SLICE",
                  "ARRAY_CONSTRUCTOR",
                  "STRUCT_EXTRACT")),
          Map.entry("FUNCTION", Set.of("FUNCTION")),
          Map.entry("SUBQUERY", Set.of("SUBQUERY")),
          Map.entry("STAR", Set.of("STAR")),
          Map.entry("LAMBDA", Set.of("LAMBDA")),
          Map.entry("POSITIONAL_REFERENCE", Set.of("POSITIONAL_REFERENCE")),
          // The target of a cast (DuckDB 2.x); only built-in types, never one from a schema.
          Map.entry("TYPE", Set.of("TYPE")));

  /** The only table function: expanding a list. range and generate_series can amplify rows. */
  private static final Set<String> ALLOWED_TABLE_FUNCTIONS = Set.of("unnest");

  /**
   * Functions and operators a query may call, as the parser names them. An allowlist, not a
   * denylist: DuckDB's memory_limit does not cover a single function building a giant value
   * (repeat('a', 2e9) reached 4 GB, a scalar range(3e8) 21 GB, list_resize 25 GB, none stopped by
   * the timeout), so nothing whose output size comes from an argument is here (repeat, lpad, rpad,
   * range, generate_series, list_resize, format, printf, bar, replace), and nothing that reads the
   * environment, settings, files or databases (getenv, current_setting, duckdb_*, read_*).
   */
  static final Set<String> ALLOWED_FUNCTIONS =
      Set.of(
          // operators
          "+",
          "-",
          "*",
          "/",
          "//",
          "%",
          "^",
          "**",
          "||",
          "~~",
          "!~~",
          "~~*",
          "!~~*",
          // aggregates
          "count",
          "count_star",
          "count_if",
          "countif",
          "sum",
          "avg",
          "mean",
          "min",
          "max",
          "median",
          "mode",
          "quantile",
          "quantile_cont",
          "quantile_disc",
          "stddev",
          "stddev_samp",
          "stddev_pop",
          "variance",
          "var_samp",
          "var_pop",
          "arg_max",
          "arg_min",
          "argmax",
          "argmin",
          "max_by",
          "min_by",
          "any_value",
          "first",
          "last",
          "bool_and",
          "bool_or",
          "string_agg",
          "group_concat",
          "list",
          "array_agg",
          "corr",
          // window
          "rank",
          "dense_rank",
          "row_number",
          "percent_rank",
          "cume_dist",
          "ntile",
          "lag",
          "lead",
          "first_value",
          "last_value",
          "nth_value",
          // math
          "abs",
          "round",
          "floor",
          "ceil",
          "ceiling",
          "trunc",
          "sqrt",
          "power",
          "pow",
          "ln",
          "log",
          "log10",
          "log2",
          "exp",
          "greatest",
          "least",
          "sign",
          // conditionals
          "coalesce",
          "ifnull",
          "nullif",
          "if",
          "iif",
          // text
          "lower",
          "upper",
          "lcase",
          "ucase",
          "length",
          "len",
          "strlen",
          "concat",
          "concat_ws",
          "left",
          "right",
          "substring",
          "substr",
          "trim",
          "ltrim",
          "rtrim",
          "contains",
          "starts_with",
          "ends_with",
          "prefix",
          "suffix",
          "strpos",
          "position",
          "instr",
          "split_part",
          "string_split",
          "regexp_matches",
          "regexp_extract",
          "regexp_replace",
          "strip_accents",
          // dates and times
          "date_part",
          "datepart",
          "date_diff",
          "datediff",
          "date_sub",
          "date_trunc",
          "datetrunc",
          "date_add",
          "strftime",
          "year",
          "month",
          "day",
          "hour",
          "minute",
          "second",
          "dayofweek",
          "isodow",
          "dayname",
          "monthname",
          "week",
          "weekofyear",
          "quarter",
          "epoch",
          "make_date",
          "today",
          "current_date",
          "now",
          "current_timestamp",
          "age",
          "to_seconds",
          "to_minutes",
          "to_hours",
          "to_days",
          // lists and structs
          "list_contains",
          "list_has",
          "array_contains",
          "array_has",
          "list_has_any",
          "list_has_all",
          "array_has_any",
          "array_has_all",
          "list_position",
          "list_indexof",
          "array_position",
          "list_extract",
          "array_extract",
          "list_element",
          "array_length",
          "list_distinct",
          "array_distinct",
          "list_sort",
          "array_sort",
          "list_reverse_sort",
          "list_slice",
          "array_slice",
          "list_value",
          "list_transform",
          "array_transform",
          "list_apply",
          "list_filter",
          "array_filter",
          "list_aggregate",
          "list_aggr",
          "list_sum",
          "list_min",
          "list_max",
          "list_avg",
          "list_count",
          "list_unique",
          "flatten",
          "unnest",
          "list_concat",
          "array_concat",
          "list_cat",
          "array_cat",
          "struct_pack",
          "struct_extract",
          "row");

  /**
   * The SQL is not a channel for free text: a quoted literal or a column alias reaches the user as
   * a cell or a header, so an injected question could make the model write anything there ({@code
   * SELECT 'any text' AS "any title"}). Real queries quote short names ('%loud%', 'support',
   * '2025-06-01') and name columns with a word or two.
   */
  static final int MAX_LITERAL_CHARS = 50;

  /** All quoted literals of a query together (concatenating many short ones). */
  static final int MAX_LITERALS_CHARS = 200;

  static final int MAX_ALIAS_CHARS = 40;

  /** Levels the executor's wrapper adds around a validated query (subquery and per-type cuts). */
  static final int WRAPPER_DEPTH = 16;

  static final String TOO_DEEP =
      "A consulta é aninhada demais (expressões ou subconsultas dentro de outras); simplifique-a.";

  /** The functions a query may call (operators included), for the LLM's prompt. */
  public static Set<String> allowedFunctions() {
    return ALLOWED_FUNCTIONS;
  }

  private final int maxSqlLength;
  private final int maxDepth;
  private final ObjectMapper queryJson;
  private final ObjectMapper wrappedJson;

  /**
   * @param maxDepth JSON nesting levels of the parse tree accepted in a query: real questions use
   *     about 9 to 20, and each {@code ||} adds 3 (a long chain multiplies memory)
   */
  public SqlValidator(int maxSqlLength, int maxDepth) {
    if (maxDepth + WRAPPER_DEPTH > 250) {
      throw new IllegalArgumentException("maxDepth too large for DuckDB's parser: " + maxDepth);
    }
    this.maxSqlLength = maxSqlLength;
    this.maxDepth = maxDepth;
    this.queryJson = mapper(maxDepth);
    this.wrappedJson = mapper(maxDepth + WRAPPER_DEPTH);
  }

  private static ObjectMapper mapper(int depth) {
    return new ObjectMapper(
        JsonFactory.builder()
            .streamReadConstraints(StreamReadConstraints.builder().maxNestingDepth(depth).build())
            .build());
  }

  /**
   * Validates {@code sql} on {@code connection} (only parsed there, never executed) and returns the
   * canonical SQL to run.
   *
   * @param tables tables and views the query may read, lower case
   * @throws QueryRejectedException with a reason the LLM can act on
   */
  String validate(Connection connection, String sql, Set<String> tables) throws SQLException {
    return validate(connection, sql, tables, queryJson);
  }

  /** Validates the executor's wrapper around an already validated query: a little deeper. */
  String validateWrapped(Connection connection, String sql, Set<String> tables)
      throws SQLException {
    return validate(connection, sql, tables, wrappedJson);
  }

  int maxDepth() {
    return maxDepth;
  }

  private String validate(Connection connection, String sql, Set<String> tables, ObjectMapper json)
      throws SQLException {
    checkLength(sql, maxSqlLength);
    String serialized = scalar(connection, "SELECT json_serialize_sql(?)::VARCHAR", sql);
    JsonNode tree;
    try {
      tree = json.readTree(serialized);
    } catch (StreamConstraintsException e) {
      throw new QueryRejectedException(TOO_DEEP);
    } catch (IOException e) {
      throw new IllegalStateException("DuckDB returned invalid JSON for a parse tree", e);
    }
    if (tree.path("error").asBoolean()) {
      if ("parser".equals(tree.path("error_type").asText())) {
        String message = tree.path("error_message").asText();
        if (message.toLowerCase(Locale.ROOT).contains("max expression depth")) {
          // Our own text: the model must not be told to raise the limit.
          throw new QueryRejectedException(TOO_DEEP);
        }
        String detail = DuckDbError.parser(message).detailForModel();
        if (message.toUpperCase(Locale.ROOT).contains("NEAR \"QUALIFY\"")) {
          // The models keep writing ORDER BY before QUALIFY and fall back to LIMIT, which drops
          // ties: say where it goes.
          detail += " QUALIFY vem depois de GROUP BY e HAVING e antes de ORDER BY e LIMIT.";
        }
        throw new QueryRejectedException(detail);
      }
      throw new QueryRejectedException(
          "Só é permitida uma consulta SELECT (leitura). Comandos que alteram dados, configuração"
              + " ou arquivos não são aceitos.");
    }
    JsonNode statements = tree.path("statements");
    if (statements.size() != 1) {
      throw new QueryRejectedException(
          "Envie exatamente uma consulta SELECT; vieram " + statements.size() + ".");
    }
    String top = statements.path(0).path("node").path("type").asText();
    if (!TOP_NODES.contains(top)) {
      throw new QueryRejectedException("Só é permitida uma consulta SELECT (tipo " + top + ").");
    }

    Set<String> cteNames = new HashSet<>();
    collectCteNames(tree, cteNames);
    List<String> problems = new ArrayList<>();
    check(tree, tables, cteNames, problems);
    checkText(tree, problems);
    if (!problems.isEmpty()) {
      throw new QueryRejectedException(String.join(" ", new LinkedHashSet<>(problems)));
    }
    try {
      return scalar(connection, "SELECT json_deserialize_sql(CAST(? AS JSON))", serialized);
    } catch (SQLException e) {
      // Not expected below the depth limit; a rejection keeps the reason for the model.
      throw new QueryRejectedException(TOO_DEEP);
    }
  }

  /** Rejects empty SQL and SQL longer than {@code maxSqlLength} characters. */
  static void checkLength(String sql, int maxSqlLength) {
    if (sql == null || sql.isBlank()) {
      throw new QueryRejectedException("A consulta está vazia.");
    }
    if (sql.length() > maxSqlLength) {
      throw new QueryRejectedException(
          "A consulta tem %d caracteres; o máximo é %d.".formatted(sql.length(), maxSqlLength));
    }
  }

  private static void collectCteNames(JsonNode node, Set<String> names) {
    if (node.isObject()) {
      for (JsonNode entry : node.path("cte_map").path("map")) {
        names.add(entry.path("key").asText().toLowerCase(Locale.ROOT));
      }
    }
    if (node.isContainerNode()) {
      node.forEach(child -> collectCteNames(child, names));
    }
  }

  private static void check(
      JsonNode node, Set<String> tables, Set<String> cteNames, List<String> problems) {
    if (node.isObject() && node.has("from_table")) {
      checkTableRef(node.get("from_table"), problems);
    }
    if (node.isObject() && node.has("class")) {
      checkExpression(node, problems);
    }
    if (node.isObject()) {
      switch (node.path("type").asText()) {
        case "BASE_TABLE" -> checkTable(node, tables, cteNames, problems);
        case "TABLE_FUNCTION" -> {
          String name = lower(node.path("function").path("function_name").asText());
          if (!ALLOWED_TABLE_FUNCTIONS.contains(name)) {
            problems.add(
                "A função de tabela %s não é permitida; leia só as tabelas do schema (unnest pode)."
                    .formatted(name));
          }
        }
        case "FUNCTION" -> checkFunction(node, problems);
        case "RECURSIVE_CTE_NODE" ->
            problems.add("WITH RECURSIVE não é permitido; escreva a consulta sem recursão.");
        default -> {
          if ("CTE_MATERIALIZE_NEVER".equals(node.path("materialized").asText())) {
            // Inlined at every use: two uses per level double the plan (2^20 copies of a table).
            problems.add(
                "CTE com NOT MATERIALIZED não é permitida; use WITH nome AS (...) sem essa opção.");
          }
          if (node.path("type").asText().startsWith("WINDOW_")) {
            checkFunction(node, problems);
          }
        }
      }
    }
    if (node.isContainerNode()) {
      node.forEach(child -> check(child, tables, cteNames, problems));
    }
  }

  /** Quoted literals and aliases: short, as a query needs them (see {@link #MAX_LITERAL_CHARS}). */
  private static void checkText(JsonNode tree, List<String> problems) {
    int[] total = {0};
    walk(
        tree,
        node -> {
          String alias = node.path("alias").asText("");
          if (alias.length() > MAX_ALIAS_CHARS) {
            problems.add(
                "Nomes de coluna e apelidos têm no máximo %d caracteres; use um nome curto."
                    .formatted(MAX_ALIAS_CHARS));
          }
          if ("VALUE_CONSTANT".equals(node.path("type").asText())) {
            // DuckDB 2.x: {"literal": {"kind": "STRING", "text": ...}}; 1.x: {"value": {"value":
            // ...}}. Both, so an upgrade of the driver cannot turn the check off quietly.
            JsonNode text =
                node.has("literal")
                    ? node.path("literal").path("text")
                    : node.path("value").path("value");
            if (text.isTextual()) {
              int length = text.asText().length();
              total[0] += length;
              if (length > MAX_LITERAL_CHARS) {
                problems.add(
                    ("Textos entre aspas têm no máximo %d caracteres; compare nomes com ILIKE e um"
                            + " trecho curto.")
                        .formatted(MAX_LITERAL_CHARS));
              }
            }
          }
        });
    if (total[0] > MAX_LITERALS_CHARS) {
      problems.add(
          "Os textos entre aspas da consulta somam mais de %d caracteres; a consulta deve ler os"
              + " dados do banco, não escrever texto.".formatted(MAX_LITERALS_CHARS));
    }
  }

  private static void walk(JsonNode node, java.util.function.Consumer<JsonNode> visit) {
    if (node.isObject()) {
      visit.accept(node);
    }
    if (node.isContainerNode()) {
      node.forEach(child -> walk(child, visit));
    }
  }

  private static void checkTableRef(JsonNode ref, List<String> problems) {
    if (ref == null || ref.isNull()) {
      return;
    }
    String type = ref.path("type").asText();
    if ("SHOW_REF".equals(type)) {
      problems.add(
          "SHOW, DESCRIBE e SUMMARIZE não são permitidos; o schema já está no prompt. Escreva um"
              + " SELECT sobre as tabelas.");
    } else if (!ALLOWED_TABLE_REFS.contains(type)) {
      problems.add(
          "Esse tipo de FROM (%s) não é permitido; use tabelas, subconsultas, joins ou unnest."
              .formatted(type));
    } else if ("JOIN".equals(type)) {
      checkTableRef(ref.get("left"), problems);
      checkTableRef(ref.get("right"), problems);
    }
  }

  private static void checkTable(
      JsonNode node, Set<String> tables, Set<String> cteNames, List<String> problems) {
    String name = lower(node.path("table_name").asText());
    String schema = lower(node.path("schema_name").asText());
    String catalog = node.path("catalog_name").asText();
    boolean qualified = !catalog.isEmpty() || !(schema.isEmpty() || "main".equals(schema));
    boolean known = tables.contains(name) || (schema.isEmpty() && cteNames.contains(name));
    if (qualified || !known) {
      String shown = schema.isEmpty() ? name : schema + "." + name;
      problems.add("A tabela %s não existe ou não é permitida.".formatted(shown));
    }
  }

  /** One expression node against {@link #ALLOWED_EXPRESSIONS}. */
  static void checkExpression(JsonNode node, List<String> problems) {
    String kind = node.path("class").asText();
    String type = node.path("type").asText();
    boolean allowed =
        "WINDOW".equals(kind)
            ? type.startsWith("WINDOW_")
            : ALLOWED_EXPRESSIONS.getOrDefault(kind, Set.of()).contains(type);
    if ("TYPE".equals(kind)
        && (!node.path("catalog").asText().isEmpty() || !node.path("schema").asText().isEmpty())) {
      allowed = false;
    }
    if (!allowed) {
      problems.add(
          ("A expressão %s não é permitida; use colunas, constantes, comparações, CASE, CAST,"
                  + " subconsultas e as funções permitidas.")
              .formatted(type.isEmpty() ? kind : type));
    }
  }

  private static void checkFunction(JsonNode node, List<String> problems) {
    String name = lower(node.path("function_name").asText());
    boolean qualified =
        !node.path("schema").asText().isEmpty() || !node.path("catalog").asText().isEmpty();
    if (qualified || !ALLOWED_FUNCTIONS.contains(name)) {
      problems.add(
          ("A função %s não está entre as funções permitidas (agregações, janelas, matemática,"
                  + " texto, datas e listas comuns).")
              .formatted(name));
    }
  }

  private static String scalar(Connection connection, String sql, String argument)
      throws SQLException {
    try (PreparedStatement statement = connection.prepareStatement(sql)) {
      statement.setString(1, argument);
      try (ResultSet rs = statement.executeQuery()) {
        rs.next();
        return rs.getString(1);
      }
    }
  }

  private static String lower(String value) {
    return value.toLowerCase(Locale.ROOT);
  }
}
