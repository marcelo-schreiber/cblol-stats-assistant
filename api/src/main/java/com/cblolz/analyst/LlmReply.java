package com.cblolz.analyst;

import java.math.BigDecimal;

/**
 * What one LLM call returned and cost. The cost is estimated from the tokens and the model's
 * prices: Spring AI does not pass the provider's own cost field through.
 *
 * @param cachedTokens prompt tokens served from the provider's cache (cheaper)
 * @param reasoningTokens part of {@code completionTokens} spent reasoning
 * @param model the model that answered (with a fallback chain, not always the first one)
 */
public record LlmReply(
    String content,
    int promptTokens,
    int cachedTokens,
    int completionTokens,
    int reasoningTokens,
    BigDecimal costUsd,
    long millis,
    String model) {

  /** This reply, also charged with {@code extraUsd} (failed calls that came before it). */
  public LlmReply withExtraCost(BigDecimal extraUsd) {
    if (extraUsd.signum() == 0) {
      return this;
    }
    return new LlmReply(
        content,
        promptTokens,
        cachedTokens,
        completionTokens,
        reasoningTokens,
        costUsd.add(extraUsd),
        millis,
        model);
  }
}
