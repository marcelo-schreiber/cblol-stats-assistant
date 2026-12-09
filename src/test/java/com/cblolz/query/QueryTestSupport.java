package com.cblolz.query;

import com.cblolz.TestDatabase;
import java.nio.file.Path;
import java.time.Duration;
import org.springframework.util.unit.DataSize;

/** Limits as in application.yml, over the fixture database, with knobs for each test. */
final class QueryTestSupport {

  private QueryTestSupport() {}

  static QueryProperties limits() {
    return limits(TestDatabase.fixture(), Duration.ofSeconds(5), 2, Duration.ofSeconds(2));
  }

  static QueryProperties limits(
      Path database, Duration timeout, int maxConcurrent, Duration busyWait) {
    return limits(database, timeout, maxConcurrent, busyWait, worker());
  }

  static QueryProperties limits(QueryProperties.Worker worker) {
    return limits(TestDatabase.fixture(), Duration.ofSeconds(5), 2, Duration.ofSeconds(2), worker);
  }

  static QueryProperties limits(
      Path database,
      Duration timeout,
      int maxConcurrent,
      Duration busyWait,
      QueryProperties.Worker worker) {
    return new QueryProperties(
        database,
        200,
        2000,
        100,
        262_144,
        timeout,
        "128MB",
        1,
        10_000,
        64,
        maxConcurrent,
        busyWait,
        worker);
  }

  static QueryProperties.Worker worker() {
    return new QueryProperties.Worker(
        DataSize.ofMegabytes(256),
        DataSize.ofMegabytes(64),
        Duration.ofSeconds(30),
        Duration.ofSeconds(2),
        false);
  }

  static SqlValidator validator() {
    return new SqlValidator(10_000, 64);
  }

  static QueryEngine engine(ReadOnlyDatabase database, QueryProperties limits) {
    return new QueryEngine(database, validator(), limits);
  }
}
