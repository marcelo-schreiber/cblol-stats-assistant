package com.cblolanalista.leaguepedia;

import static java.nio.charset.StandardCharsets.UTF_8;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.zip.GZIPOutputStream;

/** A local HTTP server standing in for lol.fandom.com/api.php in tests. */
public final class FakeMediaWiki implements AutoCloseable {

  public record Request(String method, Map<String, String> params, Map<String, String> headers) {
    public String param(String name) {
      return params.get(name);
    }

    public String header(String name) {
      return headers.get(name);
    }
  }

  public record Response(int status, String body, Map<String, String> headers, boolean gzip) {
    public static Response json(String body) {
      return new Response(200, body, Map.of(), false);
    }

    public static Response status(int status) {
      return new Response(status, "", Map.of(), false);
    }

    Response withHeader(String name, String value) {
      Map<String, String> all = new LinkedHashMap<>(headers);
      all.put(name, value);
      return new Response(status, body, all, gzip);
    }

    Response gzipped() {
      return new Response(status, body, headers, true);
    }
  }

  public static final Response OK = Response.json("{\"batchcomplete\":\"\"}");
  public static final Response RATE_LIMITED =
      Response.json(
          "{\"error\":{\"code\":\"ratelimited\",\"info\":\"You've exceeded your rate limit.\"}}");

  private final HttpServer server;
  private final List<Request> requests = new CopyOnWriteArrayList<>();

  public FakeMediaWiki(Function<Request, Response> handler) throws IOException {
    server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
    server.createContext(
        "/api.php",
        exchange -> {
          Request request = toRequest(exchange);
          requests.add(request);
          respond(exchange, handler.apply(request));
        });
    server.start();
  }

  /** Answers the given responses in order, repeating the last one. */
  static Function<Request, Response> sequence(Response... responses) {
    List<Response> list = Arrays.asList(responses);
    AtomicInteger next = new AtomicInteger();
    return request -> list.get(Math.min(next.getAndIncrement(), list.size() - 1));
  }

  public URI apiUrl() {
    return URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/api.php");
  }

  public List<Request> requests() {
    return requests;
  }

  @Override
  public void close() {
    server.stop(0);
  }

  private static Request toRequest(HttpExchange exchange) throws IOException {
    Map<String, String> params = new LinkedHashMap<>();
    parseForm(exchange.getRequestURI().getRawQuery(), params);
    if ("POST".equals(exchange.getRequestMethod())) {
      parseForm(new String(exchange.getRequestBody().readAllBytes(), UTF_8), params);
    }
    Map<String, String> headers = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
    exchange.getRequestHeaders().forEach((name, values) -> headers.put(name, values.get(0)));
    return new Request(exchange.getRequestMethod(), params, headers);
  }

  private static void parseForm(String form, Map<String, String> into) {
    if (form == null || form.isEmpty()) {
      return;
    }
    for (String pair : form.split("&")) {
      int eq = pair.indexOf('=');
      into.put(
          URLDecoder.decode(pair.substring(0, eq), UTF_8),
          URLDecoder.decode(pair.substring(eq + 1), UTF_8));
    }
  }

  private static void respond(HttpExchange exchange, Response response) throws IOException {
    byte[] body = response.body().getBytes(UTF_8);
    if (response.gzip()) {
      ByteArrayOutputStream compressed = new ByteArrayOutputStream();
      try (OutputStream gzip = new GZIPOutputStream(compressed)) {
        gzip.write(body);
      }
      body = compressed.toByteArray();
      exchange.getResponseHeaders().add("Content-Encoding", "gzip");
    }
    response.headers().forEach((name, value) -> exchange.getResponseHeaders().add(name, value));
    exchange.getResponseHeaders().add("Content-Type", "application/json");
    exchange.sendResponseHeaders(response.status(), body.length == 0 ? -1 : body.length);
    try (OutputStream out = exchange.getResponseBody()) {
      out.write(body);
    }
  }
}
