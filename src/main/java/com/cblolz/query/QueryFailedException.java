package com.cblolz.query;

/**
 * The SQL was valid but did not finish: DuckDB error, timeout, too much memory, no free slot, or no
 * database.
 */
public final class QueryFailedException extends QueryException {

  private static final long serialVersionUID = 1L;

  /** Why it failed; each kind has its own message for the user. */
  public enum Kind {
    ERROR("Não consegui consultar os dados para essa pergunta."),
    TIMEOUT("A consulta demorou demais. Tente uma pergunta mais específica."),
    MEMORY("A consulta exigiu memória demais. Tente uma pergunta mais específica."),
    BUSY("Servidor ocupado, tente de novo em alguns segundos."),
    UNAVAILABLE("Os dados não estão disponíveis no momento.");

    final String userMessage;

    Kind(String userMessage) {
      this.userMessage = userMessage;
    }
  }

  private final Kind kind;

  public QueryFailedException(Kind kind, String detailForModel, Throwable cause) {
    super(kind.userMessage, detailForModel, cause);
    this.kind = kind;
  }

  public Kind kind() {
    return kind;
  }
}
