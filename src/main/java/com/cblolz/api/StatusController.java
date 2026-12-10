package com.cblolz.api;

import com.cblolz.query.SafeQueryExecutor;
import java.util.Locale;
import org.springframework.context.annotation.Profile;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * {@code GET /api/status}: whether a question would be answered now, so the front-end can say "the
 * server is waking up" instead of waiting on a question. Separate from {@code /actuator/health},
 * Render's check, which must answer as soon as the app is up, worker or not. Cheap and side-effect
 * free (it never starts a worker), so it is outside the questions' rate limit; it says nothing else
 * about the server.
 */
@RestController
@Profile("!ingest & !transform")
@RequestMapping("/api")
class StatusController {

  private final SafeQueryExecutor executor;

  StatusController(SafeQueryExecutor executor) {
    this.executor = executor;
  }

  @GetMapping(path = "/status", produces = MediaType.APPLICATION_JSON_VALUE)
  ResponseEntity<StatusResponse> status() {
    return ResponseEntity.ok()
        .cacheControl(CacheControl.noStore())
        .body(new StatusResponse(executor.workerState().name().toLowerCase(Locale.ROOT)));
  }

  /**
   * @param status {@code ready}, {@code starting} or {@code unavailable}
   */
  record StatusResponse(String status) {}
}
