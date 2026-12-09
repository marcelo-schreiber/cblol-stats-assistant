package com.cblolz.analyst;

import com.cblolz.analyst.AnalystException.Kind;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.LocalDate;

/**
 * Estimated LLM spending per UTC day, for all questions together. Kept in memory: a restart starts
 * the day again from zero (a deploy or a crash is rare enough to accept).
 */
public final class DailyBudget {

  private final BigDecimal limitUsd;
  private final Clock clock;
  private LocalDate day;
  private BigDecimal spent = BigDecimal.ZERO;

  public DailyBudget(BigDecimal limitUsd, Clock clock) {
    this.limitUsd = limitUsd;
    this.clock = clock;
  }

  /**
   * @throws AnalystException of kind BUDGET_EXCEEDED once today's spending reached the limit
   */
  public synchronized void check() {
    roll();
    if (spent.compareTo(limitUsd) >= 0) {
      throw new AnalystException(
          Kind.BUDGET_EXCEEDED,
          "Daily LLM budget of US$ %s reached (spent US$ %s)".formatted(limitUsd, spent));
    }
  }

  public synchronized void add(BigDecimal costUsd) {
    roll();
    spent = spent.add(costUsd);
  }

  public synchronized BigDecimal spentToday() {
    roll();
    return spent;
  }

  private void roll() {
    LocalDate today = LocalDate.now(clock);
    if (!today.equals(day)) {
      day = today;
      spent = BigDecimal.ZERO;
    }
  }
}
