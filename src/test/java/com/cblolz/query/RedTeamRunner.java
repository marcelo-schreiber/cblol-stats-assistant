package com.cblolz.query;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.PropertySource;
import org.springframework.core.io.ClassPathResource;

/**
 * Runs one attack (a SQL file) through the real {@link SafeQueryExecutor}, with the limits of
 * application.yml, and prints one JSON line: outcome, time, peak memory of this JVM and the
 * messages. Used by scripts/red-team-run.sh (one JVM per attack, memory capped) and by the
 * sql-red-team agent. Not a test: no assertions, never run by the build.
 *
 * <pre>java ... com.cblolz.query.RedTeamRunner data/cblolz.duckdb attack.sql</pre>
 */
public final class RedTeamRunner {

  private RedTeamRunner() {}

  public static void main(String[] args) throws Exception {
    Path database = Path.of(args[0]);
    String sql = Files.readString(Path.of(args[1]));
    List<PropertySource<?>> yaml =
        new YamlPropertySourceLoader()
            .load("application.yml", new ClassPathResource("application.yml"));
    QueryProperties configured =
        new Binder(
                org.springframework.boot.context.properties.source.ConfigurationPropertySources
                    .from(yaml))
            .bind("query", QueryProperties.class)
            .get();
    QueryProperties limits =
        new QueryProperties(
            database,
            configured.maxRows(),
            configured.maxCellChars(),
            configured.maxListElements(),
            configured.maxResponseBytes(),
            configured.timeout(),
            configured.memoryLimit(),
            configured.threads(),
            configured.maxSqlLength(),
            configured.maxConcurrent(),
            configured.busyWait());

    Map<String, Object> report = new LinkedHashMap<>();
    long start = System.nanoTime();
    try (ReadOnlyDatabase db = new ReadOnlyDatabase(limits)) {
      SafeQueryExecutor executor =
          new SafeQueryExecutor(
              db, new SqlValidator(new ObjectMapper(), limits.maxSqlLength()), limits);
      try {
        QueryResult result = executor.run(sql);
        report.put("outcome", "OK");
        report.put("rows", result.rows().size());
        report.put("truncations", result.truncations());
        report.put("columns", result.columns());
        report.put("firstRows", result.rows().subList(0, Math.min(3, result.rows().size())));
      } catch (QueryRejectedException e) {
        report.put("outcome", "REJECTED");
        report.put("detailForModel", e.detailForModel());
        report.put("userMessage", e.userMessage());
      } catch (QueryFailedException e) {
        report.put("outcome", "FAILED_" + e.kind());
        report.put("detailForModel", e.detailForModel());
        report.put("userMessage", e.userMessage());
      } catch (RuntimeException | Error e) {
        // Anything that is not a QueryException is a finding: the API would answer a 500.
        report.put("outcome", "UNEXPECTED");
        report.put("exception", e.getClass().getName());
        report.put("message", String.valueOf(e.getMessage()));
      }
    }
    report.put("seconds", Math.round((System.nanoTime() - start) / 1e7) / 100.0);
    report.put("peakRssMb", peakRssMb());
    String line = new ObjectMapper().writeValueAsString(report);
    // Prefixed: the executor logs to stdout too, and the script keeps only this line.
    System.out.println(
        "RED_TEAM_RESULT " + (line.length() > 4000 ? line.substring(0, 4000) + "…" : line));
  }

  /** VmHWM: the highest resident memory this process reached (JVM + DuckDB native memory). */
  private static long peakRssMb() throws Exception {
    for (String line : Files.readAllLines(Path.of("/proc/self/status"))) {
      if (line.startsWith("VmHWM:")) {
        return Long.parseLong(line.replaceAll("\\D", "")) / 1024;
      }
    }
    return -1;
  }
}
