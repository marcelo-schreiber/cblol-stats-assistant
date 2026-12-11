package com.cblolz.analyst;

import com.cblolz.analyst.AnalystException.Kind;
import com.cblolz.analyst.LlmProperties.ModelProfile;
import com.cblolz.analyst.LlmProperties.StructuredOutput;
import com.cblolz.analyst.LlmProperties.Thinking;
import java.io.IOException;
import java.io.InputStream;
import java.math.BigDecimal;
import java.math.MathContext;
import java.net.URI;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.openai.OpenAiChatModel;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.ai.openai.api.OpenAiApi;
import org.springframework.ai.openai.api.ResponseFormat;
import org.springframework.ai.retry.NonTransientAiException;
import org.springframework.ai.retry.TransientAiException;
import org.springframework.http.HttpMethod;
import org.springframework.http.client.ClientHttpResponse;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.lang.NonNull;
import org.springframework.retry.support.RetryTemplate;
import org.springframework.web.client.ResponseErrorHandler;
import org.springframework.web.client.RestClient;

/**
 * {@link LlmClient} over Spring AI's OpenAI client, pointed at any OpenAI-compatible provider. Per
 * model profile: JSON Schema or JSON mode for the SQL; enable_thinking always sent (Gemma turns
 * reasoning off on its own with a response_format when it is missing), plus thinking_budget or
 * reasoning_effort when reasoning is on. Retries only HTTP 429 and 5xx, a few times and briefly
 * (Spring AI's default is 10 attempts with waits of minutes); 401 and 402 stop at once.
 */
public final class SpringAiLlmClient implements LlmClient {

  private static final Logger log = LoggerFactory.getLogger(SpringAiLlmClient.class);

  /** What the SQL call must return. */
  static final String SQL_SCHEMA =
      """
      {
        "type": "object",
        "properties": {
          "sql": {"type": ["string", "null"]},
          "assumptions": {"type": "array", "items": {"type": "string"}},
          "cannot_answer": {"type": ["string", "null"]}
        },
        "required": ["sql", "assumptions", "cannot_answer"],
        "additionalProperties": false
      }\
      """;

  /** What the answer call must return: a short text, or a sentence and a list of items. */
  static final String ANSWER_SCHEMA =
      """
      {
        "type": "object",
        "properties": {
          "text": {"type": "string"},
          "items": {
            "type": ["array", "null"],
            "items": {
              "type": "object",
              "properties": {
                "label": {"type": "string"},
                "value": {"type": "string"}
              },
              "required": ["label", "value"],
              "additionalProperties": false
            }
          }
        },
        "required": ["text", "items"],
        "additionalProperties": false
      }\
      """;

  private static final BigDecimal MILLION = BigDecimal.valueOf(1_000_000);

  private final LlmProperties properties;
  private volatile OpenAiChatModel chatModel;

  public SpringAiLlmClient(LlmProperties properties) {
    this.properties = properties;
  }

  @Override
  public LlmReply complete(List<Message> messages, Mode mode) {
    if (!properties.configured()) {
      throw new AnalystException(
          Kind.LLM_MISCONFIGURED, "No API key: set LLM_API_KEY or EMPIRIOLABS_API_KEY");
    }
    long start = System.nanoTime();
    ChatResponse response;
    try {
      response = chatModel().call(new Prompt(springMessages(messages), options(mode)));
    } catch (HttpFailure e) {
      throw e.toAnalystException();
    } catch (RetryableHttpFailure e) {
      throw new AnalystException(
          Kind.LLM_UNAVAILABLE,
          Kind.LLM_UNAVAILABLE.userMessage(),
          "LLM failed after retries: " + e.getMessage(),
          e);
    } catch (RuntimeException e) {
      // Time-outs, connection errors, unreadable responses: the provider may have run (and billed)
      // the call without the reply arriving, so it counts at its worst case.
      throw new AnalystException(
              Kind.LLM_UNAVAILABLE,
              Kind.LLM_UNAVAILABLE.userMessage(),
              "LLM call failed: " + e.getClass().getSimpleName() + ": " + e.getMessage(),
              e)
          .withCostUsd(
              properties.worstCaseCostUsd(properties.model(), Message.chars(messages), mode));
    }
    long millis = Duration.ofNanos(System.nanoTime() - start).toMillis();
    return reply(response, millis);
  }

  /** Request options for this call: model, limits, output format and reasoning. */
  OpenAiChatOptions options(Mode mode) {
    ModelProfile profile = properties.profile();
    boolean thinking = mode == Mode.SQL && properties.thinking() == Thinking.ON;
    int maxTokens = properties.maxOutputTokens(mode);
    OpenAiChatOptions.Builder options =
        OpenAiChatOptions.builder()
            .model(properties.model())
            .maxTokens(maxTokens)
            .temperature(properties.temperature());
    if (properties.seed() != null) {
      options.seed(properties.seed());
    }
    Map<String, Object> extra = new LinkedHashMap<>();
    extra.put("enable_thinking", thinking);
    if (thinking) {
      switch (profile.thinkingLimit()) {
        case BUDGET -> extra.put("thinking_budget", properties.thinkingBudget());
        case EFFORT -> options.reasoningEffort(properties.reasoningEffort());
        case NONE -> {
          // Nothing to set: the model reasons as long as it wants.
        }
      }
    }
    options.extraBody(extra);
    // Both calls return JSON: the SQL plan, or the answer as a text or a list.
    options.responseFormat(
        profile.structuredOutput() == StructuredOutput.JSON_SCHEMA
            ? ResponseFormat.builder()
                .type(ResponseFormat.Type.JSON_SCHEMA)
                .jsonSchema(
                    ResponseFormat.JsonSchema.builder()
                        .name(mode == Mode.SQL ? "sql_plan" : "answer")
                        .schema(mode == Mode.SQL ? SQL_SCHEMA : ANSWER_SCHEMA)
                        .strict(true)
                        .build())
                .build()
            : ResponseFormat.builder().type(ResponseFormat.Type.JSON_OBJECT).build());
    return options.build();
  }

  private LlmReply reply(ChatResponse response, long millis) {
    String content =
        response.getResult() == null || response.getResult().getOutput().getText() == null
            ? ""
            : response.getResult().getOutput().getText();
    var usage = response.getMetadata().getUsage();
    int prompt = orZero(usage.getPromptTokens());
    int completion = orZero(usage.getCompletionTokens());
    int cached = 0;
    int reasoning = 0;
    if (usage.getNativeUsage() instanceof OpenAiApi.Usage details) {
      if (details.promptTokensDetails() != null) {
        cached = orZero(details.promptTokensDetails().cachedTokens());
      }
      if (details.completionTokenDetails() != null) {
        reasoning = orZero(details.completionTokenDetails().reasoningTokens());
      }
    }
    return new LlmReply(
        content,
        prompt,
        cached,
        completion,
        reasoning,
        cost(prompt, cached, completion),
        millis,
        properties.model());
  }

  /** Estimated from the tokens and the profile's prices (US$ per million tokens). */
  BigDecimal cost(int prompt, int cached, int completion) {
    ModelProfile profile = properties.profile();
    int fresh = Math.max(0, prompt - cached);
    return profile
        .inputPrice()
        .multiply(BigDecimal.valueOf(fresh))
        .add(profile.cachedInputPrice().multiply(BigDecimal.valueOf(cached)))
        .add(profile.outputPrice().multiply(BigDecimal.valueOf(completion)))
        .divide(MILLION, MathContext.DECIMAL64);
  }

  private static int orZero(Integer value) {
    return value == null ? 0 : value;
  }

  private static List<org.springframework.ai.chat.messages.Message> springMessages(
      List<Message> messages) {
    return messages.stream()
        .<org.springframework.ai.chat.messages.Message>map(m ->
            switch (m.role()) {
              case SYSTEM -> new SystemMessage(m.text());
              case USER -> new UserMessage(m.text());
              case ASSISTANT -> new AssistantMessage(m.text());
            })
        .toList();
  }

  private OpenAiChatModel chatModel() {
    OpenAiChatModel model = chatModel;
    if (model == null) {
      synchronized (this) {
        model = chatModel;
        if (model == null) {
          model = build();
          chatModel = model;
        }
      }
    }
    return model;
  }

  private OpenAiChatModel build() {
    JdkClientHttpRequestFactory requests =
        new JdkClientHttpRequestFactory(
            HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build());
    requests.setReadTimeout(properties.callTimeout());
    OpenAiApi api =
        OpenAiApi.builder()
            .baseUrl(properties.baseUrl())
            .apiKey(properties.apiKey())
            .restClientBuilder(RestClient.builder().requestFactory(requests))
            .responseErrorHandler(new ErrorHandler())
            .build();
    RetryTemplate retry =
        RetryTemplate.builder()
            .maxAttempts(1 + properties.rateLimitRetries())
            .retryOn(RetryableHttpFailure.class)
            .exponentialBackoff(
                properties.retryBackoff(), 2, properties.retryBackoff().multipliedBy(4))
            .withListener(
                new org.springframework.retry.RetryListener() {
                  @Override
                  public <T, E extends Throwable> void onError(
                      org.springframework.retry.RetryContext context,
                      org.springframework.retry.RetryCallback<T, E> callback,
                      Throwable throwable) {
                    log.warn(
                        "LLM call attempt {} failed: {}",
                        context.getRetryCount(),
                        throwable.getMessage());
                  }
                })
            .build();
    return OpenAiChatModel.builder()
        .openAiApi(api)
        .defaultOptions(OpenAiChatOptions.builder().model(properties.model()).build())
        .retryTemplate(retry)
        .build();
  }

  /** HTTP 429 and 5xx: worth another attempt. */
  static final class RetryableHttpFailure extends TransientAiException {

    private static final long serialVersionUID = 1L;

    RetryableHttpFailure(String message) {
      super(message);
    }
  }

  /** Any other HTTP error: no new attempt. */
  static final class HttpFailure extends NonTransientAiException {

    private static final long serialVersionUID = 1L;

    private final int status;

    HttpFailure(int status, String message) {
      super(message);
      this.status = status;
    }

    AnalystException toAnalystException() {
      Kind kind =
          switch (status) {
            case 401, 403 -> Kind.LLM_MISCONFIGURED;
            case 402 -> Kind.LLM_OUT_OF_CREDIT;
            default -> Kind.LLM_UNAVAILABLE;
          };
      return new AnalystException(kind, kind.userMessage(), getMessage(), this);
    }
  }

  private static final class ErrorHandler implements ResponseErrorHandler {

    @Override
    public boolean hasError(@NonNull ClientHttpResponse response) throws IOException {
      return response.getStatusCode().isError();
    }

    @Override
    public void handleError(
        @NonNull URI url, @NonNull HttpMethod method, @NonNull ClientHttpResponse response)
        throws IOException {
      int status = response.getStatusCode().value();
      String message = "HTTP %d from the LLM: %s".formatted(status, excerpt(response));
      if (status == 429 || status >= 500) {
        throw new RetryableHttpFailure(message);
      }
      throw new HttpFailure(status, message);
    }

    /** The start of the error body (the provider's message; never the request, so no key). */
    private static String excerpt(ClientHttpResponse response) {
      try (InputStream body = response.getBody()) {
        String text = new String(body.readNBytes(300), StandardCharsets.UTF_8);
        return text.replaceAll("\\s+", " ").strip();
      } catch (IOException e) {
        return "(no body)";
      }
    }
  }
}
