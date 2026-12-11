package com.cblolz.analyst;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.cblolz.analyst.AnalystException.Kind;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import org.junit.jupiter.api.Test;

class DailyBudgetTest {

  /** A clock the test moves. */
  private static final class MovableClock extends Clock {
    Instant now = Instant.parse("2026-12-09T23:00:00Z");

    @Override
    public ZoneId getZone() {
      return ZoneOffset.UTC;
    }

    @Override
    public Clock withZone(ZoneId zone) {
      return this;
    }

    @Override
    public Instant instant() {
      return now;
    }
  }

  @Test
  void refusesOnceTheDayReachesTheLimitAndStartsAgainTheNextDay() {
    MovableClock clock = new MovableClock();
    DailyBudget budget = new DailyBudget(new BigDecimal("0.11"), clock);

    budget.reserve(new BigDecimal("0.06")).settle(new BigDecimal("0.06"));
    budget.reserve(new BigDecimal("0.05")).settle(new BigDecimal("0.05"));
    assertThat(budget.spentToday()).isEqualByComparingTo("0.11");
    assertThatThrownBy(() -> budget.reserve(new BigDecimal("0.0001")))
        .isInstanceOfSatisfying(
            AnalystException.class,
            e -> {
              assertThat(e.kind()).isEqualTo(Kind.BUDGET_EXCEEDED);
              assertThat(e.getMessage()).contains("0.11");
            });

    clock.now = Instant.parse("2026-12-10T00:00:01Z");
    budget.reserve(new BigDecimal("0.0001"));
    assertThat(budget.spentToday()).isZero();
  }

  @Test
  void callsRunningAtTheSameTimeCannotPassTheLimitTogether() {
    DailyBudget budget = new DailyBudget(new BigDecimal("0.10"), new MovableClock());

    DailyBudget.Reservation first = budget.reserve(new BigDecimal("0.06"));
    // Nothing is spent yet, but the first call may still cost 0.06.
    assertThatThrownBy(() -> budget.reserve(new BigDecimal("0.06")))
        .isInstanceOfSatisfying(
            AnalystException.class, e -> assertThat(e.kind()).isEqualTo(Kind.BUDGET_EXCEEDED));
    assertThat(budget.reservedToday()).isEqualByComparingTo("0.06");

    first.settle(new BigDecimal("0.01"));
    assertThat(budget.reservedToday()).isZero();
    assertThat(budget.spentToday()).isEqualByComparingTo("0.01");
    budget.reserve(new BigDecimal("0.06"));
  }

  @Test
  void aReservationIsSettledOnce() {
    DailyBudget budget = new DailyBudget(new BigDecimal("0.10"), new MovableClock());
    DailyBudget.Reservation call = budget.reserve(new BigDecimal("0.02"));

    call.settle(new BigDecimal("0.02"));
    call.settle(new BigDecimal("0.02"));

    assertThat(budget.spentToday()).isEqualByComparingTo("0.02");
    assertThat(budget.reservedToday()).isZero();
  }

  @Test
  void aCallThatCrossesMidnightIsSpentOnTheNewDay() {
    MovableClock clock = new MovableClock();
    DailyBudget budget = new DailyBudget(new BigDecimal("0.10"), clock);
    DailyBudget.Reservation call = budget.reserve(new BigDecimal("0.05"));

    clock.now = Instant.parse("2026-12-10T00:00:01Z");
    call.settle(new BigDecimal("0.01"));

    assertThat(budget.spentToday()).isEqualByComparingTo("0.01");
    assertThat(budget.reservedToday()).isZero();
  }
}
