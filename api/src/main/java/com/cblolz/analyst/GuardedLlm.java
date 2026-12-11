package com.cblolz.analyst;

import com.cblolz.analyst.AnalystException.Kind;
import com.cblolz.analyst.LlmClient.Message;
import com.cblolz.analyst.LlmClient.Mode;
import java.math.BigDecimal;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * LLM calls within a question's limits: call count, the daily budget and the deadline. A call's
 * worst case is reserved on the budget first and settled afterwards with what it cost: the reply's
 * cost, or the worst case when the call is abandoned at the deadline or fails after the provider
 * may have billed it.
 */
final class GuardedLlm implements AutoCloseable {

  private final LlmClient llm;
  private final LlmProperties properties;
  private final DailyBudget budget;
  private final ExecutorService calls = Executors.newVirtualThreadPerTaskExecutor();

  GuardedLlm(LlmClient llm, LlmProperties properties, DailyBudget budget) {
    this.llm = llm;
    this.properties = properties;
    this.budget = budget;
  }

  LlmReply call(List<Message> messages, Mode mode, QuestionRun run) {
    if (run.llmCalls >= properties.maxLlmCalls()) {
      throw new AnalystException(Kind.NO_VALID_SQL, "LLM call limit reached");
    }
    long remaining = run.remainingNanos() - (mode == Mode.SQL ? run.answerReserveNanos : 0);
    if (remaining <= 0) {
      throw new AnalystException(Kind.TIMEOUT, "Question deadline passed");
    }
    List<Message> snapshot = List.copyOf(messages);
    DailyBudget.Reservation reservation =
        budget.reserve(properties.worstCaseCostUsd(Message.chars(snapshot), mode));
    run.llmCalls++;
    BigDecimal charged = reservation.worstUsd();
    try {
      Future<LlmReply> future = calls.submit(() -> llm.complete(snapshot, mode));
      try {
        LlmReply reply = future.get(remaining, TimeUnit.NANOSECONDS);
        charged = reply.costUsd();
        run.add(reply);
        return reply;
      } catch (TimeoutException e) {
        future.cancel(true);
        throw new AnalystException(
            Kind.TIMEOUT, Kind.TIMEOUT.userMessage(), "Question deadline passed during a call", e);
      } catch (ExecutionException e) {
        if (e.getCause() instanceof AnalystException failure) {
          charged = failure.costUsd();
          throw failure;
        }
        throw new AnalystException(
            Kind.LLM_UNAVAILABLE,
            Kind.LLM_UNAVAILABLE.userMessage(),
            "LLM call failed: " + e.getCause(),
            e.getCause());
      } catch (InterruptedException e) {
        future.cancel(true);
        Thread.currentThread().interrupt();
        throw new AnalystException(Kind.TIMEOUT, Kind.TIMEOUT.userMessage(), "Interrupted", e);
      }
    } finally {
      reservation.settle(charged);
      run.charge(charged);
    }
  }

  /** Stops taking calls; calls still running are abandoned. */
  @Override
  public void close() {
    calls.shutdownNow();
  }
}
