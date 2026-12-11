package com.cblolz.analyst;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.function.LongSupplier;

/** The deadline and the counters of one question. Used by one thread. */
final class QuestionRun {

  private final LongSupplier nanoTime;
  private final String configuredModel;
  private final boolean thinking;
  private final long start;
  private final long deadline;

  /** Time kept for the answer call: no SQL call eats into it. */
  final long answerReserveNanos;

  int llmCalls;
  int sqlAttempts;
  int heavyQueries;
  private int promptTokens;
  private int cachedTokens;
  private int completionTokens;
  private int reasoningTokens;

  /** Every call's cost, failed ones at their worst case when they may have been billed. */
  private BigDecimal cost = BigDecimal.ZERO;

  /** The models that answered, in order (more than one when the chain fell back). */
  private final Set<String> models = new LinkedHashSet<>();

  QuestionRun(LongSupplier nanoTime, LlmProperties properties, boolean writeAnswer) {
    this.nanoTime = nanoTime;
    this.configuredModel = properties.model();
    this.thinking = properties.thinking() == LlmProperties.Thinking.ON;
    this.start = nanoTime.getAsLong();
    this.deadline = start + properties.questionTimeout().toNanos();
    this.answerReserveNanos = writeAnswer ? properties.answerReserve().toNanos() : 0;
  }

  long remainingNanos() {
    return deadline - nanoTime.getAsLong();
  }

  /** Counts a reply's tokens and who wrote it (its cost comes through {@link #charge}). */
  void add(LlmReply reply) {
    promptTokens += reply.promptTokens();
    cachedTokens += reply.cachedTokens();
    completionTokens += reply.completionTokens();
    reasoningTokens += reply.reasoningTokens();
    if (reply.model() != null) {
      models.add(reply.model());
    }
  }

  void charge(BigDecimal usd) {
    cost = cost.add(usd);
  }

  BigDecimal cost() {
    return cost;
  }

  /** Who answered: the models that replied, or the configured one before any reply. */
  String model() {
    return models.isEmpty() ? configuredModel : String.join(",", models);
  }

  Answer.Usage usage() {
    return new Answer.Usage(
        model(),
        thinking,
        llmCalls,
        sqlAttempts,
        heavyQueries,
        promptTokens,
        cachedTokens,
        completionTokens,
        reasoningTokens,
        cost,
        Duration.ofNanos(nanoTime.getAsLong() - start).toMillis());
  }
}
