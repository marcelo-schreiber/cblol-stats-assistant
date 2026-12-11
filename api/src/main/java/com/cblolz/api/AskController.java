package com.cblolz.api;

import com.cblolz.analyst.Analyst;
import com.cblolz.analyst.AnalystException;
import com.cblolz.analyst.Answer;
import jakarta.servlet.http.HttpServletRequest;
import java.math.BigDecimal;
import java.time.Duration;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Profile;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * {@code POST /api/ask}: a question in Portuguese in, the answer, the SQL, the assumptions and the
 * rows out. Every client IP has a budget ({@link RateLimiter}); errors are {@link ApiError}s.
 */
@RestController
@Profile("!ingest & !transform")
@RequestMapping("/api")
class AskController {

  private static final Logger log = LoggerFactory.getLogger(AskController.class);

  private final Analyst analyst;
  private final RateLimiter limiter;
  private final ApiProperties properties;

  /** Questions answered at the same time, from everyone together (C2). */
  private final Semaphore slots;

  private final ApiMetrics metrics;

  AskController(
      Analyst analyst, RateLimiter limiter, ApiProperties properties, ApiMetrics metrics) {
    this.analyst = analyst;
    this.metrics = metrics;
    this.limiter = limiter;
    this.properties = properties;
    this.slots = new Semaphore(properties.maxConcurrentQuestions(), true);
  }

  @PostMapping(
      path = "/ask",
      consumes = MediaType.APPLICATION_JSON_VALUE,
      produces = MediaType.APPLICATION_JSON_VALUE)
  AskResponse ask(@RequestBody AskRequest body, HttpServletRequest request) {
    String ip = ClientIp.of(request, properties.clientIp());
    RateLimiter.Refusal refusal = limiter.start(ip);
    if (refusal != null) {
      log.info("POST /api/ask refused ({}) ip={}", refusal.reason(), ClientIp.hash(ip));
      metrics.count("RATE_LIMITED_" + refusal.reason());
      throw new RateLimitedException(refusal);
    }
    long start = System.nanoTime();
    int heavy = 0;
    BigDecimal cost = BigDecimal.ZERO;
    String outcome = "OK";
    boolean slot = false;
    try {
      slot = acquire();
      if (!slot) {
        throw new AnalystException(AnalystException.Kind.BUSY, "All question slots are busy");
      }
      Answer answer = analyst.ask(body == null ? null : body.question());
      heavy = answer.usage().heavyQueries();
      cost = answer.usage().costUsd();
      return AskResponse.of(answer);
    } catch (AnalystException e) {
      heavy = e.heavyQueries();
      cost = e.costUsd();
      outcome = e.kind().name();
      throw e;
    } catch (RuntimeException e) {
      outcome = "INTERNAL";
      throw e;
    } finally {
      metrics.count(outcome);
      metrics.count("HEAVY_QUERY", heavy);
      if (slot) {
        slots.release();
      }
      limiter.finish(ip, heavy, cost);
      log.info(
          "POST /api/ask {} ip={} heavy={} ms={}",
          outcome,
          ClientIp.hash(ip),
          heavy,
          Duration.ofNanos(System.nanoTime() - start).toMillis());
    }
  }

  private boolean acquire() {
    try {
      return slots.tryAcquire(properties.questionWait().toNanos(), TimeUnit.NANOSECONDS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return false;
    }
  }
}
