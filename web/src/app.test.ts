import { afterEach, beforeEach, describe, expect, it } from "vitest";
import page from "../index.html?raw";
import { start, type App, type AppOptions } from "./app";

type Reply = () => Response | Promise<Response>;

function json(status: number, body: unknown, headers: Record<string, string> = {}): Response {
  return new Response(JSON.stringify(body), {
    status,
    headers: { "Content-Type": "application/json", ...headers },
  });
}

/**
 * A fake API: queued replies per path; the last status reply repeats. A status of "offline" fails
 * like a fetch blocked by CORS; statusDelayMs holds each status reply (a sleeping server).
 */
function fakeApi(statuses: string[], answers: Reply[], statusDelayMs = 0) {
  const asked: string[] = [];
  let statusCalls = 0;
  const fn = async (url: string | URL | Request, init?: RequestInit) => {
    const path = new URL(String(url), "http://site").pathname;
    if (path === "/api/status") {
      const status = statuses[Math.min(statusCalls++, statuses.length - 1)]!;
      if (statusDelayMs > 0) await new Promise((resolve) => setTimeout(resolve, statusDelayMs));
      if (status === "offline") throw new TypeError("NetworkError");
      return json(200, { status });
    }
    asked.push(JSON.parse(String(init?.body)).question);
    const next = answers.shift();
    if (!next) throw new Error("unexpected question");
    return next();
  };
  return { fetch: fn as typeof fetch, asked, statusCalls: () => statusCalls };
}

const ANSWER = {
  answer: "Houve 194 jogos.",
  sql: "SELECT count(*) FROM games",
  assumptions: [],
  data: { columns: ["games"], rows: [[194]] },
  notes: [],
};

const $ = <T extends HTMLElement>(selector: string) => document.querySelector<T>(selector)!;
const until = async (check: () => boolean, ms = 2000) => {
  const deadline = Date.now() + ms;
  while (!check()) {
    if (Date.now() > deadline) throw new Error("timed out waiting");
    await new Promise((resolve) => setTimeout(resolve, 5));
  }
};

let app: App | undefined;

beforeEach(() => {
  const parsed = new DOMParser().parseFromString(page, "text/html");
  parsed.querySelectorAll("script").forEach((script) => script.remove());
  document.body.replaceChildren(...parsed.body.childNodes);
  window.history.replaceState(null, "", "/");
});

afterEach(() => app?.stop());

function launch(api: ReturnType<typeof fakeApi>, extra: Partial<AppOptions> = {}) {
  app = start(document, {
    baseUrl: "",
    fetch: api.fetch,
    pollDelayMs: { starting: 1, offline: 1, unavailable: 1 },
    wakeTimeoutMs: 500,
    backgroundPollMs: 50,
    ...extra,
  });
  return app;
}

function setVisibility(state: DocumentVisibilityState) {
  Object.defineProperty(document, "visibilityState", { value: state, configurable: true });
  document.dispatchEvent(new Event("visibilitychange"));
}

describe("the status in the corner", () => {
  afterEach(() => setVisibility("visible"));

  it("says the server is waking up while the first check is slow", async () => {
    const api = fakeApi(["ready"], [], 80);
    const app = launch(api, { slowCheckMs: 20 });

    await until(() => $("#server-status").textContent === "Acordando");
    await until(() => app.status() === "ready");
    expect($("#server-status").textContent).toBe("Pronto");
  });

  it("says waking up, not offline, while it still checks, and offline once it gives up", async () => {
    const api = fakeApi(["offline"], []);
    const app = launch(api, { backgroundPollMs: 60 });

    await until(() => app.status() === "offline");
    expect($("#server-status").textContent).toBe("Acordando");
    await until(() => $("#server-status").textContent === "Sem conexão");
  });

  it("checks again while the page is visible, so ready stays true", async () => {
    const api = fakeApi(["ready", "starting", "ready"], []);
    const app = launch(api, { refreshMs: 20 });
    await until(() => app.status() === "ready");

    await until(() => api.statusCalls() >= 3);
    expect(app.status()).toBe("ready");
  });

  it("a hidden page stops checking and lets the server sleep", async () => {
    const api = fakeApi(["ready"], []);
    const app = launch(api, { refreshMs: 20 });
    await until(() => app.status() === "ready");
    setVisibility("hidden");
    const before = api.statusCalls();

    await new Promise((resolve) => setTimeout(resolve, 80));

    expect(api.statusCalls()).toBe(before);
    setVisibility("visible");
    await until(() => api.statusCalls() > before);
  });

  it("an old ready is checked again before asking", async () => {
    const api = fakeApi(["ready", "starting", "ready"], [() => json(200, ANSWER)]);
    const app = launch(api, { refreshMs: 40 });
    await until(() => app.status() === "ready");
    // Hidden: no refresh, so the ready gets old (the server may have gone back to sleep).
    setVisibility("hidden");
    await new Promise((resolve) => setTimeout(resolve, 60));
    expect(api.statusCalls()).toBe(1);

    await app.submit("Quantos jogos?");

    expect(api.statusCalls()).toBe(3);
    expect(api.asked).toEqual(["Quantos jogos?"]);
    expect($(".result-answer").textContent).toBe("Houve 194 jogos.");
  });
});

describe("the page", () => {
  it("asks a ready server and shows the answer", async () => {
    const api = fakeApi(["ready"], [() => json(200, ANSWER)]);
    const app = launch(api);
    await until(() => app.status() === "ready");
    expect($("#server-status").textContent).toBe("Pronto");

    $<HTMLTextAreaElement>("#question").value = "  Quantos jogos?  ";
    await app.submit($<HTMLTextAreaElement>("#question").value);

    expect(api.asked).toEqual(["Quantos jogos?"]);
    expect($("#result-band").hidden).toBe(false);
    expect($(".result-answer").textContent).toBe("Houve 194 jogos.");
    expect($("td").textContent).toBe("194");
    expect(new URL(window.location.href).searchParams.get("q")).toBe("Quantos jogos?");
    expect($<HTMLButtonElement>("#ask-button").disabled).toBe(false);
  });

  it("waits for a sleeping server to wake before asking", async () => {
    const api = fakeApi(["starting", "starting", "ready"], [() => json(200, ANSWER)]);
    const app = launch(api);

    await app.submit("Quantos jogos?");

    expect(api.statusCalls()).toBeGreaterThanOrEqual(3);
    expect(api.asked).toEqual(["Quantos jogos?"]);
    expect($(".result-answer").textContent).toBe("Houve 194 jogos.");
  });

  it("gives up on a server that never wakes, without asking", async () => {
    const api = fakeApi(["starting"], []);
    const app = launch(api);

    await app.submit("Quantos jogos?");

    expect(api.asked).toEqual([]);
    expect($(".result-error").textContent).toContain("não acordou a tempo");
  });

  it("asks anyway when the worker failed to start: the question retries it", async () => {
    const api = fakeApi(
      ["unavailable"],
      [
        () =>
          json(
            503,
            { error: "UNAVAILABLE", message: "Banco indisponível." },
            { "Retry-After": "5" },
          ),
      ],
    );
    const app = launch(api);
    await until(() => app.status() === "unavailable");

    await app.submit("Quantos jogos?");

    expect(api.asked).toEqual(["Quantos jogos?"]);
    expect($(".result-error").textContent).toContain("Banco indisponível.");
  });

  it("waits as long as the API asks after a 429, and sends nothing meanwhile", async () => {
    const api = fakeApi(
      ["ready"],
      [() => json(429, { error: "RATE_LIMITED", message: "Calma." }, { "Retry-After": "30" })],
    );
    const app = launch(api);
    await until(() => app.status() === "ready");

    await app.submit("Um?");
    await app.submit("Dois?");

    expect(api.asked).toEqual(["Um?"]);
    const button = $<HTMLButtonElement>("#ask-button");
    expect(button.disabled).toBe(true);
    expect(button.textContent).toBe("Aguarde 30 s");
    expect($<HTMLButtonElement>("[data-example]").disabled).toBe(true);
    expect($(".result-error").textContent).toContain("Muitas perguntas seguidas");
  });

  it("refuses an empty or too long question without calling the API", async () => {
    const api = fakeApi(["ready"], []);
    const app = launch(api);

    await app.submit("   ");
    expect($(".result-error").textContent).toContain("Escreva uma pergunta.");
    await app.submit("x".repeat(501));
    expect($(".result-error").textContent).toContain("até 500 caracteres");
    expect(api.asked).toEqual([]);
  });

  it("an example asks its question", async () => {
    const api = fakeApi(["ready"], [() => json(200, ANSWER)]);
    const app = launch(api);
    await until(() => app.status() === "ready");
    const example = $<HTMLButtonElement>("[data-example]");

    example.click();
    await until(() => api.asked.length === 1 && document.querySelector(".result-answer") !== null);

    expect(api.asked[0]).toBe(example.dataset.example);
    expect($<HTMLTextAreaElement>("#question").value).toBe(example.dataset.example);
  });

  it("a shared link fills the box but never asks by itself", async () => {
    window.history.replaceState(null, "", "/?q=Quem%20ganhou%3F");
    const api = fakeApi(["ready"], []);
    const app = launch(api);
    await until(() => app.status() === "ready");

    expect($<HTMLTextAreaElement>("#question").value).toBe("Quem ganhou?");
    expect($("#counter").textContent).toBe("12/500");
    expect(api.asked).toEqual([]);
  });
});
