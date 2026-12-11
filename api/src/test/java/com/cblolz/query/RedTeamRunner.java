package com.cblolz.query;

import com.cblolz.analyst.QueryFeedback;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.bind.PropertySourcesPlaceholdersResolver;
import org.springframework.boot.context.properties.source.ConfigurationPropertySources;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.PropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.ClassPathResource;

/**
 * Runs one attack (a SQL file) through the real {@link SafeQueryExecutor}, as the app runs it (a
 * worker process capped by the operating system), with the limits of application.yml, and prints
 * one JSON line: outcome, time, peak memory of the worker and of this JVM, worker restarts and the
 * messages. Used by scripts/red-team-run.sh (one JVM per attack, memory capped) and by the
 * red-team-whitebox agent. Not a test: no assertions, never run by the build.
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
    // ${...} in application.yml resolve against the environment, as in the app (the Docker image
    // sets QUERY_WORKER_RUN_AS_USER and QUERY_WORKER_SETPRIV).
    StandardEnvironment environment = new StandardEnvironment();
    yaml.forEach(environment.getPropertySources()::addLast);
    QueryProperties c =
        new Binder(
                ConfigurationPropertySources.from(yaml),
                new PropertySourcesPlaceholdersResolver(environment))
            .bind("query", QueryProperties.class)
            .get();
    QueryProperties limits =
        new QueryProperties(
            database,
            c.maxRows(),
            c.maxCellChars(),
            c.maxListElements(),
            c.maxResponseBytes(),
            c.timeout(),
            c.memoryLimit(),
            c.threads(),
            c.maxSqlLength(),
            c.maxDepth(),
            c.maxConcurrent(),
            c.busyWait(),
            c.worker());

    Map<String, Object> report = new LinkedHashMap<>();
    long start = System.nanoTime();
    try (SafeQueryExecutor executor = new SafeQueryExecutor(limits)) {
      executor.warmUp();
      start = System.nanoTime();
      try {
        QueryResult result = executor.run(sql);
        report.put("outcome", "OK");
        report.put("rows", result.rows().size());
        report.put("truncations", result.truncations());
        report.put("columns", result.columns());
        report.put("firstRows", result.rows().subList(0, Math.min(3, result.rows().size())));
      } catch (QueryRejectedException e) {
        report.put("outcome", "REJECTED");
        report.put("detailForModel", QueryFeedback.forModel(e));
        report.put("userMessage", QueryFeedback.forUser(e));
      } catch (QueryFailedException e) {
        report.put("outcome", "FAILED_" + e.kind());
        report.put("detailForModel", QueryFeedback.forModel(e));
        report.put("userMessage", QueryFeedback.forUser(e));
      } catch (RuntimeException | Error e) {
        // Anything that is not a QueryException is a finding: the API would answer a 500.
        report.put("outcome", "UNEXPECTED");
        report.put("exception", e.getClass().getName());
        report.put("message", String.valueOf(e.getMessage()));
      }
      report.put("seconds", Math.round((System.nanoTime() - start) / 1e7) / 100.0);
      // Did the worker survive? It is replaced after a memory error, a deadline or a crash.
      report.put("workerAlive", executor.worker().pid().isPresent());
      report.put("workerPeakRssMb", executor.worker().lastPeakRssKb() / 1024);
      // A small query after the attack: the executor still answers (with a new worker if needed).
      try {
        executor.run("SELECT count(*) FROM games");
        report.put("afterwards", "OK");
      } catch (QueryException e) {
        report.put("afterwards", e.getClass().getSimpleName() + ": " + QueryFeedback.forModel(e));
      }
      report.put("workerStarts", executor.worker().starts());
    }
    report.put("runnerPeakRssMb", peakRssMb());
    String line = new ObjectMapper().writeValueAsString(report);
    // Prefixed: the app logs to stdout too, and the script keeps only this line.
    System.out.println(
        "RED_TEAM_RESULT " + (line.length() > 4000 ? line.substring(0, 4000) + "…" : line));
  }

  /** VmHWM: the highest resident memory this JVM reached (the worker is measured on its own). */
  private static long peakRssMb() throws Exception {
    for (String line : Files.readAllLines(Path.of("/proc/self/status"))) {
      if (line.startsWith("VmHWM:")) {
        return Long.parseLong(line.replaceAll("\\D", "")) / 1024;
      }
    }
    return -1;
  }
}
