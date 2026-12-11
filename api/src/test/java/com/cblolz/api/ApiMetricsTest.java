package com.cblolz.api;

import static org.assertj.core.api.Assertions.assertThat;

import com.cblolz.analyst.DailyBudget;
import java.math.BigDecimal;
import java.time.Clock;
import org.junit.jupiter.api.Test;

class ApiMetricsTest {

  @Test
  void oneLineWithTheCountsAndTheDaysSpendingThenStartsOver() {
    DailyBudget budget = new DailyBudget(new BigDecimal("0.11"), Clock.systemUTC());
    budget.reserve(new BigDecimal("0.0012")).settle(new BigDecimal("0.0012"));
    ApiMetrics metrics = new ApiMetrics(budget, false);

    metrics.count("OK");
    metrics.count("OK");
    metrics.count("RATE_LIMITED_LIMIT");
    metrics.count("HEAVY_QUERY", 0);

    assertThat(metrics.summary())
        .isEqualTo("API_STATS interval=15m {OK=2, RATE_LIMITED_LIMIT=1} spent_today_usd=0.0012");
    assertThat(metrics.summary()).isNull();
    metrics.close();
  }

  @Test
  void theTimerStopsOnClose() {
    ApiMetrics metrics = new ApiMetrics(new DailyBudget(BigDecimal.ONE, Clock.systemUTC()), true);
    metrics.count("OK");
    metrics.close();
    assertThat(metrics.drain()).isEmpty();
  }
}
