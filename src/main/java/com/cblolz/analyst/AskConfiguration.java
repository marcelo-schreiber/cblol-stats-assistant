package com.cblolz.analyst;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import java.io.PrintStream;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.boot.ApplicationRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;

/**
 * Asks one question from the command line and prints the answer as JSON, plus a summary line:
 *
 * <pre>
 * ./mvnw spring-boot:run -Dspring-boot.run.profiles=ask \
 *   -Dspring-boot.run.arguments="--question='Quem teve mais first bloods no split 2?' --llm.model=gemma-4-26b-a4b --llm.thinking=on"
 * </pre>
 *
 * Uses the real worker and the key from the environment or .env. Every question spends a little of
 * the provider's credit.
 */
@Configuration(proxyBeanMethods = false)
@Profile("ask")
class AskConfiguration {

  @Bean
  ApplicationRunner askRunner(Analyst analyst, ObjectMapper json) {
    return args -> {
      List<String> question = args.getOptionValues("question");
      if (question == null || question.isEmpty()) {
        throw new IllegalArgumentException("Use --question='...'");
      }
      run(analyst, json, String.join(" ", question), System.out);
    };
  }

  static void run(Analyst analyst, ObjectMapper json, String question, PrintStream out)
      throws Exception {
    ObjectMapper pretty = json.copy().enable(SerializationFeature.INDENT_OUTPUT);
    try {
      Answer answer = analyst.ask(question);
      out.println(pretty.writeValueAsString(answer));
      Answer.Usage usage = answer.usage();
      out.printf(
          "ASK_SUMMARY model=%s thinking=%s calls=%d sqlAttempts=%d promptTokens=%d"
              + " cachedTokens=%d completionTokens=%d reasoningTokens=%d costUsd=%s ms=%d%n",
          usage.model(),
          usage.thinking(),
          usage.llmCalls(),
          usage.sqlAttempts(),
          usage.promptTokens(),
          usage.cachedTokens(),
          usage.completionTokens(),
          usage.reasoningTokens(),
          usage.costUsd().toPlainString(),
          usage.millis());
    } catch (AnalystException e) {
      Map<String, Object> error = new LinkedHashMap<>();
      error.put("error", e.kind());
      error.put("message", e.userMessage());
      error.put("detail", e.getMessage());
      out.println(pretty.writeValueAsString(error));
    }
  }
}
