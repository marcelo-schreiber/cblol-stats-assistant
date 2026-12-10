package com.cblolz.analyst;

import static java.nio.charset.StandardCharsets.UTF_8;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/** A local OpenAI-compatible /v1/chat/completions standing in for the LLM provider in tests. */
public final class FakeLlmServer implements AutoCloseable {

  static final ObjectMapper JSON = new ObjectMapper();

  public record Request(String authorization, JsonNode body) {}

  public record Response(int status, String body, long delayMillis) {}

  private final HttpServer server;
  private final List<Request> requests = new CopyOnWriteArrayList<>();
  private final Deque<Response> script = new ArrayDeque<>();

  public FakeLlmServer() throws IOException {
    server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
    server.createContext("/v1/chat/completions", this::handle);
    server.start();
  }

  public String baseUrl() {
    return "http://127.0.0.1:" + server.getAddress().getPort();
  }

  public List<Request> requests() {
    return requests;
  }

  /** The next responses, in order; after them, a plain success. */
  public synchronized FakeLlmServer then(Response response) {
    script.add(response);
    return this;
  }

  public synchronized FakeLlmServer thenContent(String content) {
    return then(new Response(200, completion(content, 1000, 800, 50, 20), 0));
  }

  public synchronized FakeLlmServer thenStatus(int status) {
    return then(new Response(status, "{\"error\":{\"message\":\"status " + status + "\"}}", 0));
  }

  /** A chat completion as the provider sends it, usage and its own cost field included. */
  public static String completion(
      String content, int prompt, int cached, int completion, int reasoning) {
    ObjectNode root = JSON.createObjectNode();
    root.put("id", "chatcmpl-test").put("object", "chat.completion").put("created", 1);
    root.put("model", "test-model");
    ObjectNode choice = root.putArray("choices").addObject();
    choice.put("index", 0).put("finish_reason", "stop");
    choice.putObject("message").put("role", "assistant").put("content", content);
    ObjectNode usage = root.putObject("usage");
    usage.put("prompt_tokens", prompt).put("completion_tokens", completion);
    usage.put("total_tokens", prompt + completion).put("cost_usd", 0.0001);
    usage.putObject("prompt_tokens_details").put("cached_tokens", cached);
    usage.putObject("completion_tokens_details").put("reasoning_tokens", reasoning);
    return root.toString();
  }

  private void handle(HttpExchange exchange) throws IOException {
    try (exchange) {
      requests.add(
          new Request(
              exchange.getRequestHeaders().getFirst("Authorization"),
              JSON.readTree(exchange.getRequestBody().readAllBytes())));
      Response response;
      synchronized (this) {
        response =
            script.isEmpty() ? new Response(200, completion("{}", 10, 0, 1, 0), 0) : script.poll();
      }
      if (response.delayMillis() > 0) {
        Thread.sleep(response.delayMillis());
      }
      byte[] body = response.body().getBytes(UTF_8);
      exchange.getResponseHeaders().add("Content-Type", "application/json");
      exchange.sendResponseHeaders(response.status(), body.length);
      try (OutputStream out = exchange.getResponseBody()) {
        out.write(body);
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }

  @Override
  public void close() {
    server.stop(0);
  }
}
