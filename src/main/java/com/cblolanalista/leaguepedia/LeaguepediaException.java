package com.cblolanalista.leaguepedia;

import java.util.Optional;

/** A Leaguepedia request failed for good (after retries, or with a non-retryable error). */
public class LeaguepediaException extends RuntimeException {

  private static final long serialVersionUID = 1L;

  /** MediaWiki error code (e.g. {@code badvalue}), when the API returned one. */
  private final String code;

  public LeaguepediaException(String message) {
    this(null, message, null);
  }

  public LeaguepediaException(String message, Throwable cause) {
    this(null, message, cause);
  }

  LeaguepediaException(String code, String message, Throwable cause) {
    super(message, cause);
    this.code = code;
  }

  public Optional<String> code() {
    return Optional.ofNullable(code);
  }
}
