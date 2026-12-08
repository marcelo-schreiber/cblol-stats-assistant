package com.cblolz.query;

import com.cblolz.TestDatabase;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Path;
import java.time.Duration;

/** Limits as in application.yml, over the fixture database, with knobs for each test. */
final class QueryTestSupport {

  private QueryTestSupport() {}

  static QueryProperties limits() {
    return limits(TestDatabase.fixture(), Duration.ofSeconds(5), 2, Duration.ofSeconds(2));
  }

  static QueryProperties limits(
      Path database, Duration timeout, int maxConcurrent, Duration busyWait) {
    return new QueryProperties(
        database, 200, 2000, 100, 262_144, timeout, "128MB", 1, 10_000, maxConcurrent, busyWait);
  }

  static SqlValidator validator() {
    return new SqlValidator(new ObjectMapper(), 10_000);
  }

  static SafeQueryExecutor executor(ReadOnlyDatabase database, QueryProperties limits) {
    return new SafeQueryExecutor(database, validator(), limits);
  }
}
