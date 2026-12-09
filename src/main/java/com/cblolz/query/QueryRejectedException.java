package com.cblolz.query;

/** The SQL was refused before running: not a single SELECT, or it touches something not allowed. */
public final class QueryRejectedException extends QueryException {

  private static final long serialVersionUID = 1L;

  static final String USER_MESSAGE = "Não consegui montar uma consulta válida para essa pergunta.";

  public QueryRejectedException(String detailForModel) {
    super(USER_MESSAGE, detailForModel, null);
  }
}
