import { describe, expect, it } from "vitest";
import { ask, fetchStatus, parseAskResponse, parseRetryAfter } from "./api";

function json(status: number, body: unknown, headers: Record<string, string> = {}): Response {
  return new Response(JSON.stringify(body), {
    status,
    headers: { "Content-Type": "application/json", ...headers },
  });
}

function fakeFetch(...responses: (Response | Error)[]) {
  const calls: { url: string; init: RequestInit | undefined }[] = [];
  const fn = async (url: string | URL | Request, init?: RequestInit) => {
    calls.push({ url: String(url), init });
    const next = responses.shift();
    if (!next) throw new Error("no more responses");
    if (next instanceof Error) throw next;
    return next;
  };
  return { fetch: fn as typeof fetch, calls };
}

const OK = {
  answer: "Disamis, com 7 first bloods.",
  items: [{ label: "Disamis", value: "7" }],
  assumptions: ["Considerei os playoffs."],
  data: { columns: ["player", "first_bloods"], rows: [["Disamis", 7]] },
  notes: [],
};

describe("ask", () => {
  it("posts the question as JSON, without credentials, and returns the answer", async () => {
    const { fetch, calls } = fakeFetch(json(200, OK));

    const outcome = await ask("Quem?", { baseUrl: "https://api.example", fetch });

    expect(outcome).toEqual({ ok: true, response: OK });
    expect(calls[0]!.url).toBe("https://api.example/api/ask");
    expect(calls[0]!.init?.method).toBe("POST");
    expect(calls[0]!.init?.credentials).toBe("omit");
    expect(calls[0]!.init?.body).toBe(JSON.stringify({ question: "Quem?" }));
  });

  it("accepts an answer without data (the data cannot answer)", async () => {
    const body = {
      answer: "Não há dados de 2024.",
      items: [],
      assumptions: [],
      data: null,
      notes: [],
    };
    const { fetch } = fakeFetch(json(200, body));

    expect(await ask("2024?", { baseUrl: "", fetch })).toEqual({ ok: true, response: body });
  });

  it("returns the API's error with its message and Retry-After", async () => {
    const { fetch } = fakeFetch(
      json(429, { error: "RATE_LIMITED", message: "Muitas perguntas." }, { "Retry-After": "42" }),
    );

    const outcome = await ask("Oi", { baseUrl: "", fetch });

    expect(outcome).toEqual({
      ok: false,
      error: {
        kind: "api",
        code: "RATE_LIMITED",
        message: "Muitas perguntas.",
        status: 429,
        retryAfterSeconds: 42,
      },
    });
  });

  it("treats a page that is not the API (Render's proxy) as a network problem", async () => {
    const { fetch } = fakeFetch(
      new Response("<html>Bad gateway</html>", {
        status: 502,
        headers: { "Content-Type": "text/html" },
      }),
    );

    const outcome = await ask("Oi", { baseUrl: "", fetch });

    expect(outcome.ok).toBe(false);
    if (!outcome.ok) {
      expect(outcome.error.kind).toBe("network");
      expect(outcome.error.code).toBe("NETWORK");
      expect(outcome.error.status).toBe(502);
    }
  });

  it("treats a failed fetch (offline, CORS) as a network problem", async () => {
    const { fetch } = fakeFetch(new TypeError("Failed to fetch"));

    const outcome = await ask("Oi", { baseUrl: "", fetch });

    expect(outcome.ok).toBe(false);
    if (!outcome.ok) expect(outcome.error.code).toBe("NETWORK");
  });

  it("gives up after its timeout", async () => {
    const hanging = ((_: unknown, init?: RequestInit) =>
      new Promise((_, reject) => {
        init?.signal?.addEventListener("abort", () => reject(new DOMException("aborted")));
      })) as typeof fetch;

    const outcome = await ask("Oi", { baseUrl: "", fetch: hanging, timeoutMs: 10 });

    expect(outcome.ok).toBe(false);
    if (!outcome.ok) expect(outcome.error.code).toBe("TIMEOUT");
  });

  it("refuses a 200 whose body does not have the expected shape", async () => {
    for (const body of [
      { answer: 1 },
      { answer: "x", data: { columns: "a", rows: [] } },
      "texto",
    ]) {
      const { fetch } = fakeFetch(json(200, body));
      const outcome = await ask("Oi", { baseUrl: "", fetch });
      expect(outcome.ok).toBe(false);
      if (!outcome.ok) expect(outcome.error.code).toBe("BAD_RESPONSE");
    }
  });

  it("uses its own message when the API sends none", async () => {
    const { fetch } = fakeFetch(json(500, { error: "INTERNAL" }));

    const outcome = await ask("Oi", { baseUrl: "", fetch });

    if (!outcome.ok) expect(outcome.error.message).toContain("Erro interno");
  });
});

describe("parseAskResponse", () => {
  it("keeps only well-formed items and ignores a SQL field", () => {
    const parsed = parseAskResponse({
      answer: "a",
      sql: "SELECT 1",
      items: [{ label: "x", value: "1" }, { label: 2 }, "y", null],
    });

    expect(parsed?.items).toEqual([{ label: "x", value: "1" }]);
    expect(parsed).not.toHaveProperty("sql");
  });

  it("fills missing lists with empty ones", () => {
    expect(parseAskResponse({ answer: "a" })).toEqual({
      answer: "a",
      items: [],
      assumptions: [],
      data: null,
      notes: [],
    });
  });
});

describe("parseRetryAfter", () => {
  it("reads seconds and HTTP dates, within one second and one day", () => {
    const now = Date.parse("2026-12-10T12:00:00Z");
    expect(parseRetryAfter("30", now)).toBe(30);
    expect(parseRetryAfter("0", now)).toBe(1);
    expect(parseRetryAfter("999999", now)).toBe(86_400);
    expect(parseRetryAfter("Thu, 10 Dec 2026 12:01:00 GMT", now)).toBe(60);
    expect(parseRetryAfter("soon", now)).toBeUndefined();
    expect(parseRetryAfter(null, now)).toBeUndefined();
  });
});

describe("fetchStatus", () => {
  it("returns the worker's state", async () => {
    for (const status of ["ready", "starting", "unavailable"] as const) {
      const { fetch } = fakeFetch(json(200, { status }));
      expect(await fetchStatus({ baseUrl: "", fetch })).toBe(status);
    }
  });

  it("says starting while Render's proxy answers for a booting instance", async () => {
    const { fetch } = fakeFetch(new Response("Service Unavailable", { status: 503 }));
    expect(await fetchStatus({ baseUrl: "", fetch })).toBe("starting");
  });

  it("says offline when nothing answers or the answer is not the API", async () => {
    expect(await fetchStatus({ baseUrl: "", fetch: fakeFetch(new TypeError("x")).fetch })).toBe(
      "offline",
    );
    expect(
      await fetchStatus({ baseUrl: "", fetch: fakeFetch(json(200, { status: "?" })).fetch }),
    ).toBe("offline");
  });
});
