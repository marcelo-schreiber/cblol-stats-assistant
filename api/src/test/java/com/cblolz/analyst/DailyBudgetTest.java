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

    budget.check();
    budget.add(new BigDecimal("0.06"));
    budget.check();
    budget.add(new BigDecimal("0.05"));
    assertThat(budget.spentToday()).isEqualByComparingTo("0.11");
    assertThatThrownBy(budget::check)
        .isInstanceOfSatisfying(
            AnalystException.class,
            e -> {
              assertThat(e.kind()).isEqualTo(Kind.BUDGET_EXCEEDED);
              assertThat(e.getMessage()).contains("0.11");
            });

    clock.now = Instant.parse("2026-12-10T00:00:01Z");
    budget.check();
    assertThat(budget.spentToday()).isZero();
  }
}
