package com.cblolz.analyst;

import java.math.BigDecimal;

/**
 * A question that could not be answered. {@link #kind()} says why and carries a Portuguese sentence
 * safe to show to anyone; the message is the detail for the log.
 */
public final class AnalystException extends RuntimeException {

  private static final long serialVersionUID = 1L;

  public enum Kind {
    INVALID_QUESTION("Escreva uma pergunta de até %d caracteres."),
    BUDGET_EXCEEDED("O limite diário de perguntas foi atingido. Tente de novo amanhã."),
    LLM_OUT_OF_CREDIT("O serviço de IA está sem crédito no momento."),
    LLM_MISCONFIGURED("O serviço de IA não está configurado."),
    LLM_UNAVAILABLE("O serviço de IA não respondeu. Tente de novo em instantes."),
    TIMEOUT("A pergunta demorou demais para ser respondida. Tente uma pergunta mais específica."),
    NO_VALID_SQL("Não consegui montar uma consulta válida para essa pergunta."),
    BUSY("Servidor ocupado, tente de novo em alguns segundos."),
    DATA_UNAVAILABLE("Os dados não estão disponíveis no momento.");

    private final String userMessage;

    Kind(String userMessage) {
      this.userMessage = userMessage;
    }

    /** The Portuguese sentence for the user. */
    String userMessage() {
      return userMessage;
    }
  }

  private final Kind kind;
  private final String userMessage;
  private int heavyQueries;
  private BigDecimal costUsd = BigDecimal.ZERO;

  /**
   * @param detail for the log, never shown to the user
   */
  public AnalystException(Kind kind, String detail) {
    this(kind, kind.userMessage, detail, null);
  }

  AnalystException(Kind kind, String userMessage, String detail, Throwable cause) {
    super(detail, cause);
    this.kind = kind;
    this.userMessage = userMessage;
  }

  static AnalystException invalidQuestion(int maxLength) {
    return new AnalystException(
        Kind.INVALID_QUESTION,
        Kind.INVALID_QUESTION.userMessage.formatted(maxLength),
        "Invalid question",
        null);
  }

  public Kind kind() {
    return kind;
  }

  /** SQL attempts of the question that ran out of memory or time before it failed. */
  public int heavyQueries() {
    return heavyQueries;
  }

  /** Records the heavy SQL attempts of the question; returns this exception. */
  public AnalystException withHeavyQueries(int count) {
    this.heavyQueries = count;
    return this;
  }

  /**
   * What the failed work cost, as far as known: an LLM call that may have been billed counts at its
   * worst case; a failed question, everything its calls cost.
   */
  public BigDecimal costUsd() {
    return costUsd;
  }

  /** Records what the failed work cost; returns this exception. */
  public AnalystException withCostUsd(BigDecimal cost) {
    this.costUsd = cost == null ? BigDecimal.ZERO : cost;
    return this;
  }

  /** A Portuguese sentence for the user, without internal details. */
  public String userMessage() {
    return userMessage;
  }
}
