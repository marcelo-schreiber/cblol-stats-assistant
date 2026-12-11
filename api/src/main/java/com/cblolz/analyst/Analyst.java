package com.cblolz.analyst;

import com.cblolz.Sleeper;
import com.cblolz.analyst.AnalystException.Kind;
import com.cblolz.analyst.LlmClient.Message;
import com.cblolz.analyst.LlmClient.Mode;
import com.cblolz.query.QueryException;
import com.cblolz.query.QueryFailedException;
import com.cblolz.query.QueryResult;
import com.cblolz.query.SqlExecutor;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.function.LongSupplier;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Answers a question in Portuguese: asks the LLM for SQL, runs it on the safe executor, sends the
 * error back for a correction when it fails, and asks the LLM to write the answer from the rows.
 * The code drives the loop, never the model: at most {@code max-sql-attempts} SQL attempts, {@code
 * max-llm-calls} calls, {@code question-timeout} in all, and nothing once the daily budget is
 * spent. This class only drives that loop; the limits of each call are {@link GuardedLlm}'s, the
 * answer call's prompt is {@link AnswerPrompt}, and what the model writes is held to its shape by
 * {@link SqlPlan} and {@link WrittenAnswer}.
 */
public final class Analyst implements AutoCloseable {

  private static final Logger log = LoggerFactory.getLogger(Analyst.class);

  static final Duration BUSY_WAIT = Duration.ofSeconds(2);

  /** Control characters other than tab and line breaks make a question invalid. */
  private static final Pattern CONTROL = Pattern.compile("[\\p{Cc}&&[^\\t\\n\\r]]");

  private final SqlExecutor executor;
  private final LlmProperties properties;
  private final ObjectMapper json;
  private final LongSupplier nanoTime;
  private final Sleeper sleeper;
  private final GuardedLlm llm;
  private volatile SqlPrompt prompt;

  public Analyst(
      LlmClient llm,
      SqlExecutor executor,
      LlmProperties properties,
      DailyBudget budget,
      ObjectMapper json) {
    this(llm, executor, properties, budget, json, System::nanoTime, Sleeper.system());
  }

  Analyst(
      LlmClient llm,
      SqlExecutor executor,
      LlmProperties properties,
      DailyBudget budget,
      ObjectMapper json,
      LongSupplier nanoTime,
      Sleeper sleeper) {
    this.llm = new GuardedLlm(llm, properties, budget);
    this.executor = executor;
    this.properties = properties;
    this.json = json;
    this.nanoTime = nanoTime;
    this.sleeper = sleeper;
  }

  /**
   * @throws AnalystException with a kind and a Portuguese sentence for the user
   */
  public Answer ask(String question) {
    return ask(question, true);
  }

  /**
   * @param writeAnswer whether to make the last LLM call, which writes the answer from the rows;
   *     without it {@code answer} is null (the evals grade the SQL and its rows, not the text)
   * @throws AnalystException with a kind and a Portuguese sentence for the user
   */
  public Answer ask(String question, boolean writeAnswer) {
    if (question == null
        || question.isBlank()
        || question.strip().length() > properties.maxQuestionLength()
        || CONTROL.matcher(question).find()) {
      throw AnalystException.invalidQuestion(properties.maxQuestionLength());
    }
    QuestionRun run = new QuestionRun(nanoTime, properties, writeAnswer);
    try {
      Answer answer = answer(question, writeAnswer, run);
      log.info(
          "Answered with {} ({} calls, {} SQL attempts, US$ {}, {} ms): {}",
          answer.usage().model(),
          run.llmCalls,
          run.sqlAttempts,
          run.cost().toPlainString(),
          answer.usage().millis(),
          ReplyText.abbreviate(question));
      return answer;
    } catch (AnalystException e) {
      log.warn(
          "Could not answer ({}, {}, {} calls, US$ {}): {} | {}",
          e.kind(),
          run.model(),
          run.llmCalls,
          run.cost().toPlainString(),
          e.getMessage(),
          ReplyText.abbreviate(question));
      throw e.withHeavyQueries(run.heavyQueries).withCostUsd(run.cost());
    }
  }

  private Answer answer(String question, boolean writeAnswer, QuestionRun run) {
    List<Message> messages = new ArrayList<>();
    messages.add(Message.system(prompt().sqlSystem()));
    messages.add(Message.user(SqlPrompt.question(question)));
    String lastUserMessage = Kind.NO_VALID_SQL.userMessage();
    String lastDetail = "no SQL attempt";
    for (int attempt = 1; attempt <= properties.maxSqlAttempts(); attempt++) {
      if (attempt > 1 && run.remainingNanos() <= run.answerReserveNanos) {
        // Another attempt would leave no time to write the answer (C5).
        lastDetail += " (no time left for another attempt)";
        break;
      }
      LlmReply reply = llm.call(messages, Mode.SQL, run);
      run.sqlAttempts = attempt;
      SqlPlan plan = SqlPlan.parse(reply.content(), json);
      messages.add(Message.assistant(reply.content()));
      if (plan == null) {
        lastDetail = "invalid JSON: " + ReplyText.abbreviate(reply.content());
        messages.add(Message.user(SqlPrompt.invalidJson()));
        continue;
      }
      if (plan.cannotAnswer() != null) {
        return new Answer(
            SqlPlan.refusal(plan.cannotAnswer()), null, plan.assumptions(), null, run.usage());
      }
      try {
        QueryResult result = runSql(plan.sql(), run);
        if (!writeAnswer) {
          return new Answer(null, plan.sql(), plan.assumptions(), result, run.usage());
        }
        LlmReply written =
            llm.call(
                AnswerPrompt.messages(question, plan, result, executor.maxRows(), json),
                Mode.ANSWER,
                run);
        WrittenAnswer text = WrittenAnswer.parse(written.content(), json, executor.maxRows());
        return new Answer(
            text.text(), text.items(), plan.sql(), plan.assumptions(), result, run.usage());
      } catch (QueryException e) {
        lastUserMessage = QueryFeedback.forUser(e);
        lastDetail = e.getMessage();
        if (e instanceof QueryFailedException failed
            && (failed.kind() == QueryFailedException.Kind.MEMORY
                || failed.kind() == QueryFailedException.Kind.TIMEOUT)) {
          // A query out of memory or time may have cost a new worker process (~13 s on Render),
          // and an injected prompt would just send it again: the question stops here (RT-010).
          run.heavyQueries++;
          break;
        }
        messages.add(Message.user(SqlPrompt.sqlFailed(QueryFeedback.forModel(e))));
      }
    }
    throw new AnalystException(
        Kind.NO_VALID_SQL,
        lastUserMessage,
        "No valid SQL after %d attempts; last: %s".formatted(run.sqlAttempts, lastDetail),
        null);
  }

  /**
   * Runs the SQL; BUSY is tried once more after a short wait without asking the LLM again, and
   * UNAVAILABLE stops the question.
   */
  private QueryResult runSql(String sql, QuestionRun run) {
    for (int attempt = 1; ; attempt++) {
      try {
        return executor.run(sql);
      } catch (QueryFailedException e) {
        switch (e.kind()) {
          case UNAVAILABLE ->
              throw new AnalystException(
                  Kind.DATA_UNAVAILABLE, QueryFeedback.forUser(e), e.getMessage(), e);
          case BUSY -> {
            if (attempt == 2 || run.remainingNanos() < BUSY_WAIT.toNanos()) {
              throw new AnalystException(Kind.BUSY, QueryFeedback.forUser(e), e.getMessage(), e);
            }
            sleep(BUSY_WAIT);
          }
          default -> throw e;
        }
      }
    }
  }

  private SqlPrompt prompt() {
    SqlPrompt current = prompt;
    if (current == null) {
      try {
        current = new SqlPrompt(executor.schema());
      } catch (QueryFailedException e) {
        throw new AnalystException(
            Kind.DATA_UNAVAILABLE, QueryFeedback.forUser(e), e.getMessage(), e);
      }
      prompt = current;
    }
    return current;
  }

  private void sleep(Duration duration) {
    try {
      sleeper.sleep(duration);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new AnalystException(Kind.TIMEOUT, Kind.TIMEOUT.userMessage(), "Interrupted", e);
    }
  }

  /** Stops the thread pool of LLM calls. */
  @Override
  public void close() {
    llm.close();
  }
}
