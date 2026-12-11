package com.cblolz.analyst;

import com.cblolz.Sleeper;
import com.cblolz.analyst.AnalystException.Kind;
import com.cblolz.analyst.LlmClient.Message;
import com.cblolz.analyst.LlmClient.Mode;
import com.cblolz.analyst.LlmProperties.Thinking;
import com.cblolz.query.QueryException;
import com.cblolz.query.QueryFailedException;
import com.cblolz.query.QueryResult;
import com.cblolz.query.SqlExecutor;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.LongSupplier;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Answers a question in Portuguese: asks the LLM for SQL, runs it on the safe executor, sends the
 * error back for a correction when it fails, and asks the LLM to write the answer from the rows.
 * The code drives the loop, never the model: at most {@code max-sql-attempts} SQL attempts, {@code
 * max-llm-calls} calls, {@code question-timeout} in all, and nothing once the daily budget is
 * spent.
 */
public final class Analyst {

  private static final Logger log = LoggerFactory.getLogger(Analyst.class);

  /**
   * Bytes of the result shown to the LLM to write the answer; the rows are every row the executor
   * returns ({@link SqlExecutor#maxRows()}), halved until they fit.
   */
  static final int ANSWER_MAX_BYTES = 8 * 1024;

  static final Duration BUSY_WAIT = Duration.ofSeconds(2);

  /*
   * The LLM is never a free-text channel to the user: every text it writes is cut to a size that
   * fits its purpose, whatever the prompt says (an injected question can make it write anything).
   */

  /** Assumptions shown to the user; the rest is dropped. */
  static final int MAX_ASSUMPTIONS = 3;

  /** An assumption longer than this is not a short note on how the question was read: dropped. */
  static final int MAX_ASSUMPTION_CHARS = 200;

  /** A refusal longer than this becomes {@link #GENERIC_REFUSAL}. */
  static final int MAX_REFUSAL_CHARS = 300;

  static final String GENERIC_REFUSAL = "Os dados do cblolz não respondem a essa pergunta.";

  /** A text answer: one or two sentences. */
  static final int MAX_TEXT_CHARS = 280;

  /** The sentence that says what a list is. */
  static final int MAX_INTRO_CHARS = 150;

  static final int MAX_LABEL_CHARS = 80;

  static final int MAX_VALUE_CHARS = 40;

  /** When the model's answer is not the JSON asked for: the table speaks for itself. */
  static final String FALLBACK_ANSWER = "Veja o resultado na tabela.";

  /**
   * Markdown marks the model adds despite the prompt (bold, italics, code, strikethrough, a heading
   * or bullet at the start): the page shows plain text, where they would appear as is.
   */
  private static final Pattern MARKDOWN = Pattern.compile("\\*+|`+|~~|__+|^(#+|[-•]|\\d+\\.)\\s+");

  /** Control characters other than tab and line breaks make a question invalid. */
  private static final Pattern CONTROL = Pattern.compile("[\\p{Cc}&&[^\\t\\n\\r]]");

  private final LlmClient llm;
  private final SqlExecutor executor;
  private final LlmProperties properties;
  private final DailyBudget budget;
  private final ObjectMapper json;
  private final LongSupplier nanoTime;
  private final Sleeper sleeper;
  private final ExecutorService calls = Executors.newVirtualThreadPerTaskExecutor();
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
    this.llm = llm;
    this.executor = executor;
    this.properties = properties;
    this.budget = budget;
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
    Run run =
        new Run(
            nanoTime.getAsLong() + properties.questionTimeout().toNanos(),
            writeAnswer ? properties.answerReserve().toNanos() : 0);
    try {
      Answer answer = answer(question, writeAnswer, run);
      log.info(
          "Answered with {} ({} calls, {} SQL attempts, US$ {}, {} ms): {}",
          answer.usage().model(),
          run.llmCalls,
          run.sqlAttempts,
          run.cost.toPlainString(),
          answer.usage().millis(),
          abbreviate(question));
      return answer;
    } catch (AnalystException e) {
      log.warn(
          "Could not answer ({}, {}, {} calls, US$ {}): {} | {}",
          e.kind(),
          run.model(),
          run.llmCalls,
          run.cost.toPlainString(),
          e.getMessage(),
          abbreviate(question));
      throw e.withHeavyQueries(run.heavyQueries).withCostUsd(run.cost);
    }
  }

  private Answer answer(String question, boolean writeAnswer, Run run) {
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
      LlmReply reply = call(messages, Mode.SQL, run);
      run.sqlAttempts = attempt;
      SqlPlan plan = SqlPlan.parse(reply.content(), json);
      messages.add(Message.assistant(reply.content()));
      if (plan == null) {
        lastDetail = "invalid JSON: " + abbreviate(reply.content());
        messages.add(Message.user(SqlPrompt.invalidJson()));
        continue;
      }
      if (plan.cannotAnswer() != null) {
        return new Answer(
            refusal(plan.cannotAnswer()), null, plan.assumptions(), null, run.usage());
      }
      try {
        QueryResult result = runSql(plan.sql(), run);
        if (!writeAnswer) {
          return new Answer(null, plan.sql(), plan.assumptions(), result, run.usage());
        }
        LlmReply written = call(answerMessages(question, plan, result), Mode.ANSWER, run);
        Written text = Written.parse(written.content(), json, executor.maxRows());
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
  private QueryResult runSql(String sql, Run run) {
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

  /**
   * One LLM call within the limits: call count, budget and the question's deadline. The call's
   * worst case is reserved on the daily budget first and settled afterwards with what it cost: the
   * reply's cost, or the worst case when the call is abandoned or fails after the provider may have
   * billed it.
   */
  private LlmReply call(List<Message> messages, Mode mode, Run run) {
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
      run.cost = run.cost.add(charged);
    }
  }

  private List<Message> answerMessages(String question, SqlPlan plan, QueryResult result) {
    ObjectNode data = json.createObjectNode();
    ArrayNode columns = data.putArray("columns");
    result.columns().forEach(column -> columns.add(column.name()));
    List<String> notes = new ArrayList<>();
    result.truncations().forEach(t -> notes.add(QueryFeedback.note(t)));
    int shown = Math.min(result.rows().size(), executor.maxRows());
    String rows;
    while (true) {
      rows = json.valueToTree(result.rows().subList(0, shown)).toString();
      if (rows.getBytes(StandardCharsets.UTF_8).length <= ANSWER_MAX_BYTES || shown <= 1) {
        break;
      }
      shown = shown / 2;
    }
    if (shown < result.rows().size()) {
      notes.add(
          "Aqui aparecem só as primeiras %d de %d linhas do resultado."
              .formatted(shown, result.rows().size()));
    }
    StringBuilder text = new StringBuilder(SqlPrompt.question(question)).append('\n');
    if (!plan.assumptions().isEmpty()) {
      text.append("Suposições: ").append(String.join("; ", plan.assumptions())).append('\n');
    }
    text.append("SQL executado: ").append(plan.sql()).append('\n');
    text.append("Colunas: ").append(columns).append('\n');
    text.append("Linhas: ").append(rows).append('\n');
    if (!notes.isEmpty()) {
      text.append("Notas: ").append(String.join(" ", notes)).append('\n');
    }
    return List.of(Message.system(SqlPrompt.answerSystem()), Message.user(text.toString()));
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

  /** Long refusals are not what the field is for (a poem, an injected text): a fixed sentence. */
  static String refusal(String cannotAnswer) {
    String text = plain(cannotAnswer);
    return text.isEmpty() || text.length() > MAX_REFUSAL_CHARS ? GENERIC_REFUSAL : text;
  }

  /** {@code text} on one line, without markdown marks (the page shows text as is). */
  static String plain(String text) {
    String line = text.replaceAll("[\\p{Cc}\\s]+", " ").strip();
    return MARKDOWN.matcher(line).replaceAll("").replaceAll(" {2,}", " ").strip();
  }

  static String cut(String text, int maxChars) {
    if (text.length() <= maxChars) {
      return text;
    }
    int end = maxChars - 1;
    if (Character.isHighSurrogate(text.charAt(end - 1))) {
      end--;
    }
    return text.substring(0, end).stripTrailing() + "…";
  }

  private static String abbreviate(String text) {
    String flat = text == null ? "" : text.replaceAll("\\s+", " ").strip();
    return flat.length() <= 200 ? flat : flat.substring(0, 200) + "…";
  }

  /**
   * The LLM's reply to the answer call, held to its format whatever the model wrote: a text of at
   * most {@link #MAX_TEXT_CHARS}, or a sentence of at most {@link #MAX_INTRO_CHARS} and up to
   * {@code maxItems} items (one per row the API sends). Each field is one line (whitespace
   * collapsed). Anything else becomes {@link #FALLBACK_ANSWER}.
   */
  record Written(String text, List<Answer.Item> items) {

    static Written parse(String content, ObjectMapper json, int maxItems) {
      JsonNode node = jsonObject(content, json);
      String text = node == null ? null : line(node.get("text"));
      List<Answer.Item> items = new ArrayList<>();
      if (node != null && node.path("items").isArray()) {
        for (JsonNode item : node.path("items")) {
          String label = line(item.get("label"));
          if (label == null) {
            continue;
          }
          String value = line(item.get("value"));
          items.add(
              new Answer.Item(
                  cut(label, MAX_LABEL_CHARS), value == null ? "" : cut(value, MAX_VALUE_CHARS)));
          if (items.size() == maxItems) {
            break;
          }
        }
      }
      if (text == null) {
        return new Written(FALLBACK_ANSWER, items);
      }
      return new Written(cut(text, items.isEmpty() ? MAX_TEXT_CHARS : MAX_INTRO_CHARS), items);
    }

    private static String line(JsonNode node) {
      if (node == null || !node.isTextual()) {
        return null;
      }
      String text = plain(node.asText());
      return text.isEmpty() ? null : text;
    }
  }

  /** The first JSON object in {@code content} (a fenced ```json block is accepted), or null. */
  static JsonNode jsonObject(String content, ObjectMapper json) {
    if (content == null) {
      return null;
    }
    int start = content.indexOf('{');
    int end = content.lastIndexOf('}');
    if (start < 0 || end <= start) {
      return null;
    }
    try {
      JsonNode node = json.readTree(content.substring(start, end + 1));
      return node.isObject() ? node : null;
    } catch (IOException e) {
      return null;
    }
  }

  /** The LLM's reply to a SQL call: exactly one of {@code sql} and {@code cannotAnswer}. */
  record SqlPlan(String sql, List<String> assumptions, String cannotAnswer) {

    /**
     * Assumptions go to the user, who does not know the database. The prompt asks for plain
     * Portuguese, but a model that just fixed a SQL error tends to note the fix there ("o DuckDB
     * exige QUALIFY antes de ORDER BY"): such an item is dropped.
     */
    private static final Pattern TECHNICAL =
        Pattern.compile(
            "(?iu)\\b(duckdb|sql|select|qualify|order\\s+by|group\\s+by|having|join|"
                + "cl[aá]usulas?|sintaxe|tabelas?|colunas?|schema|query)\\b"
                + "|`|\\b[a-z0-9]+_[a-z0-9_]+\\b");

    static boolean isTechnical(String assumption) {
      return TECHNICAL.matcher(assumption).find();
    }

    /** Null when the reply is not the JSON asked for (a fenced ```json block is accepted). */
    static SqlPlan parse(String content, ObjectMapper json) {
      JsonNode node = jsonObject(content, json);
      if (node == null) {
        return null;
      }
      String sql = text(node.get("sql"));
      String cannotAnswer = text(node.get("cannot_answer"));
      List<String> assumptions = new ArrayList<>();
      if (node.path("assumptions").isArray()) {
        node.path("assumptions")
            .forEach(item -> {
              String text = item.isTextual() ? plain(item.asText()) : "";
              if (!text.isEmpty()
                  && text.length() <= MAX_ASSUMPTION_CHARS
                  && assumptions.size() < MAX_ASSUMPTIONS
                  && !isTechnical(text)) {
                assumptions.add(text);
              }
            });
      }
      if ((sql == null) == (cannotAnswer == null)) {
        return null;
      }
      return new SqlPlan(sql, assumptions, cannotAnswer);
    }

    private static String text(JsonNode node) {
      return node != null && node.isTextual() && !node.asText().isBlank()
          ? node.asText().strip()
          : null;
    }
  }

  /** Counters of one question. */
  private final class Run {

    final long deadline;
    final long answerReserveNanos;
    final long start = nanoTime.getAsLong();
    int llmCalls;
    int sqlAttempts;
    int heavyQueries;
    int promptTokens;
    int cachedTokens;
    int completionTokens;
    int reasoningTokens;

    /** Every call's cost, failed ones at their worst case when they may have been billed. */
    BigDecimal cost = BigDecimal.ZERO;

    /** The models that answered, in order (more than one when the chain fell back). */
    final Set<String> models = new LinkedHashSet<>();

    Run(long deadline, long answerReserveNanos) {
      this.deadline = deadline;
      this.answerReserveNanos = answerReserveNanos;
    }

    long remainingNanos() {
      return deadline - nanoTime.getAsLong();
    }

    void add(LlmReply reply) {
      promptTokens += reply.promptTokens();
      cachedTokens += reply.cachedTokens();
      completionTokens += reply.completionTokens();
      reasoningTokens += reply.reasoningTokens();
      if (reply.model() != null) {
        models.add(reply.model());
      }
    }

    /** Who answered: the models that replied, or the configured one before any reply. */
    String model() {
      return models.isEmpty() ? properties.model() : String.join(",", models);
    }

    Answer.Usage usage() {
      return new Answer.Usage(
          model(),
          properties.thinking() == Thinking.ON,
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
}
