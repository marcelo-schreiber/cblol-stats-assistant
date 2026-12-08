package com.cblolanalista.leaguepedia;

import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;

/**
 * A Cargo query ({@code action=cargoquery}). Field names follow the Cargo API: {@code tables} and
 * {@code fields} are required; {@code join_on} is required with more than one table.
 *
 * <p>An {@code order_by} is required whenever the result spans more than one page, so that
 * offset-based pagination is deterministic.
 */
public record CargoQuery(
    String tables, String fields, String where, String joinOn, String orderBy, String groupBy) {

  public CargoQuery {
    Objects.requireNonNull(tables, "tables");
    Objects.requireNonNull(fields, "fields");
  }

  public static CargoQuery from(String tables, String fields) {
    return new CargoQuery(tables, fields, null, null, null, null);
  }

  public CargoQuery withWhere(String value) {
    return new CargoQuery(tables, fields, value, joinOn, orderBy, groupBy);
  }

  public CargoQuery withJoinOn(String value) {
    return new CargoQuery(tables, fields, where, value, orderBy, groupBy);
  }

  public CargoQuery withOrderBy(String value) {
    return new CargoQuery(tables, fields, where, joinOn, value, groupBy);
  }

  public CargoQuery withGroupBy(String value) {
    return new CargoQuery(tables, fields, where, joinOn, orderBy, value);
  }

  /** API parameters for one page, sorted so equal queries produce equal cache keys. */
  Map<String, String> toParams(int limit, int offset) {
    Map<String, String> params = new TreeMap<>();
    params.put("action", "cargoquery");
    params.put("tables", tables);
    params.put("fields", fields);
    params.put("limit", Integer.toString(limit));
    params.put("offset", Integer.toString(offset));
    putIfPresent(params, "where", where);
    putIfPresent(params, "join_on", joinOn);
    putIfPresent(params, "order_by", orderBy);
    putIfPresent(params, "group_by", groupBy);
    return params;
  }

  private static void putIfPresent(Map<String, String> params, String key, String value) {
    if (value != null) {
      params.put(key, value);
    }
  }
}
