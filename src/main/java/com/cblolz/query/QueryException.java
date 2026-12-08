package com.cblolz.query;

/**
 * A query that could not run. Carries two messages: {@link #detailForModel()} is the parser or
 * DuckDB error, meant for the LLM to fix its SQL (absolute paths removed); {@link #userMessage()}
 * is a generic Portuguese sentence safe to show to anyone. The full detail goes to the log only.
 */
public abstract sealed class QueryException extends RuntimeException
    permits QueryRejectedException, QueryFailedException {

  private static final long serialVersionUID = 1L;

  private final String userMessage;
  private final String detailForModel;

  QueryException(String userMessage, String detailForModel, Throwable cause) {
    super(detailForModel, cause);
    this.userMessage = userMessage;
    this.detailForModel = detailForModel;
  }

  public String userMessage() {
    return userMessage;
  }

  public String detailForModel() {
    return detailForModel;
  }
}
