package com.cblolz.analyst;

import com.cblolz.analyst.AnalystException.Kind;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.LocalDate;

/**
 * Estimated LLM spending per UTC day, for all questions together. Kept in memory: a restart starts
 * the day again from zero (a deploy or a crash is rare enough to accept).
 *
 * <p>A call first {@linkplain #reserve reserves} its worst case (every prompt token uncached, every
 * output token used) and then {@linkplain Reservation#settle settles} what it really cost. While it
 * runs, other calls see the reservation, so calls running at the same time cannot pass the limit
 * together; and a call that never reports a cost (abandoned at the deadline, failed after the
 * provider may have billed it) is settled at its worst case instead of not at all.
 */
public final class DailyBudget {

  private final BigDecimal limitUsd;
  private final Clock clock;
  private LocalDate day;
  private BigDecimal spent = BigDecimal.ZERO;
  private BigDecimal reserved = BigDecimal.ZERO;

  public DailyBudget(BigDecimal limitUsd, Clock clock) {
    this.limitUsd = limitUsd;
    this.clock = clock;
  }

  /**
   * Holds {@code worstUsd} of today's budget for one call.
   *
   * @throws AnalystException of kind BUDGET_EXCEEDED if the spending so far, the calls running and
   *     this one could pass the limit together
   */
  public synchronized Reservation reserve(BigDecimal worstUsd) {
    roll();
    if (spent.add(reserved).add(worstUsd).compareTo(limitUsd) > 0) {
      throw new AnalystException(
          Kind.BUDGET_EXCEEDED,
          "Daily LLM budget of US$ %s reached (spent US$ %s, running US$ %s, this call up to US$ %s)"
              .formatted(limitUsd, spent, reserved, worstUsd));
    }
    reserved = reserved.add(worstUsd);
    return new Reservation(day, worstUsd);
  }

  /** What today's calls cost, settled ones only. */
  public synchronized BigDecimal spentToday() {
    roll();
    return spent;
  }

  /** Worst cases of the calls still running. */
  synchronized BigDecimal reservedToday() {
    roll();
    return reserved;
  }

  private void roll() {
    LocalDate today = LocalDate.now(clock);
    if (!today.equals(day)) {
      day = today;
      spent = BigDecimal.ZERO;
      reserved = BigDecimal.ZERO;
    }
  }

  /** One call's hold on the budget. Settled once; later settles are ignored. */
  public final class Reservation {

    private final LocalDate reservedOn;
    private final BigDecimal worstUsd;
    private boolean settled;

    private Reservation(LocalDate reservedOn, BigDecimal worstUsd) {
      this.reservedOn = reservedOn;
      this.worstUsd = worstUsd;
    }

    /** The most this call may cost. */
    public BigDecimal worstUsd() {
      return worstUsd;
    }

    /**
     * Releases the hold and counts what the call cost (on the day it ends: a call that crosses
     * midnight is spent on the new day, whose reservations started from zero).
     */
    public void settle(BigDecimal actualUsd) {
      synchronized (DailyBudget.this) {
        if (settled) {
          return;
        }
        settled = true;
        roll();
        if (reservedOn.equals(day)) {
          reserved = reserved.subtract(worstUsd).max(BigDecimal.ZERO);
        }
        spent = spent.add(actualUsd);
      }
    }
  }
}
