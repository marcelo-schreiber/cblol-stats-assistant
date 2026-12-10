package com.cblolz.api;

/** The rate limiter refused a question. */
final class RateLimitedException extends RuntimeException {

  private static final long serialVersionUID = 1L;

  private final transient RateLimiter.Refusal refusal;

  RateLimitedException(RateLimiter.Refusal refusal) {
    super(refusal.reason().name(), null, false, false);
    this.refusal = refusal;
  }

  RateLimiter.Refusal refusal() {
    return refusal;
  }
}
