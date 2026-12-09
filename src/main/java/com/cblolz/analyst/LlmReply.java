package com.cblolz.analyst;

import java.math.BigDecimal;

/**
 * What one LLM call returned and cost. The cost is estimated from the tokens and the model's
 * prices: Spring AI does not pass the provider's own cost field through.
 *
 * @param cachedTokens prompt tokens served from the provider's cache (cheaper)
 * @param reasoningTokens part of {@code completionTokens} spent reasoning
 */
public record LlmReply(
    String content,
    int promptTokens,
    int cachedTokens,
    int completionTokens,
    int reasoningTokens,
    BigDecimal costUsd,
    long millis) {}
