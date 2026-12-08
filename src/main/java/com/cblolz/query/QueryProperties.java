package com.cblolz.query;

import java.nio.file.Path;
import java.time.Duration;
import java.util.Objects;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Limits for running generated SQL. Set in application.yml under {@code query}. Every limit is
 * enforced in code or by DuckDB itself, never by the prompt.
 *
 * @param database the cblolz.duckdb file, opened read-only
 * @param maxRows rows returned at most (the query is wrapped in a LIMIT)
 * @param maxCellChars characters per text cell, cut inside DuckDB before reaching the JVM
 * @param maxListElements elements per list cell
 * @param maxResponseBytes approximate size of all returned values together
 * @param timeout statement timeout
 * @param memoryLimit DuckDB memory_limit, e.g. "128MB"
 * @param threads DuckDB threads
 * @param maxSqlLength characters of SQL accepted for validation
 * @param maxConcurrent queries running at the same time; the rest wait {@code busyWait}
 * @param busyWait how long a query waits for a free slot before giving up
 */
@ConfigurationProperties(prefix = "query")
public record QueryProperties(
    Path database,
    int maxRows,
    int maxCellChars,
    int maxListElements,
    int maxResponseBytes,
    Duration timeout,
    String memoryLimit,
    int threads,
    int maxSqlLength,
    int maxConcurrent,
    Duration busyWait) {

  public QueryProperties {
    Objects.requireNonNull(database, "query.database");
    Objects.requireNonNull(timeout, "query.timeout");
    Objects.requireNonNull(memoryLimit, "query.memory-limit");
    Objects.requireNonNull(busyWait, "query.busy-wait");
    if (maxRows < 1
        || maxCellChars < 1
        || maxListElements < 1
        || maxResponseBytes < 1
        || threads < 1
        || maxSqlLength < 1
        || maxConcurrent < 1) {
      throw new IllegalArgumentException("query.* limits must be positive");
    }
    if (!memoryLimit.matches("\\d+\\s*[KMG]i?B")) {
      throw new IllegalArgumentException("query.memory-limit must look like 128MB: " + memoryLimit);
    }
  }
}
