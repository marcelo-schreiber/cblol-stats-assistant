/**
 * The page's behaviour: the server's status (Render's free plan sleeps, and its worker can be
 * restarting), the question form, the waits the API asks for, and the result area.
 */
import { ask, fetchStatus, type AskError, type ServerStatus } from "./api";
import { MAX_QUESTION_LENGTH } from "./config";
import { formatWait } from "./format";
import { renderAnswer, renderError, renderLoading } from "./render";

export interface AppOptions {
  baseUrl: string;
  fetch?: typeof fetch;
  /** Between status checks, by the last status seen. */
  pollDelayMs?: Partial<Record<ServerStatus, number>>;
  /** How long a question waits for a sleeping server before giving up. */
  wakeTimeoutMs?: number;
  /** How long the page keeps checking a server that is not ready, with no question waiting. */
  backgroundPollMs?: number;
  /**
   * How often a visible page checks the status again, and how old a "ready" may be before a
   * question checks again first: Render's free plan sleeps after 15 min without requests.
   */
  refreshMs?: number;
  /** A status check slower than this means the server is waking up. */
  slowCheckMs?: number;
}

export interface App {
  submit(question: string): Promise<void>;
  status(): ServerStatus | "checking";
  /** Stops timers (tests). */
  stop(): void;
}

const STATUS_LABELS: Record<ServerStatus | "checking", string> = {
  checking: "Conectando",
  ready: "Pronto",
  starting: "Acordando",
  offline: "Sem conexão",
  unavailable: "Indisponível",
};

const DEFAULT_DELAYS: Record<ServerStatus, number> = {
  ready: 0,
  starting: 2_000,
  offline: 5_000,
  unavailable: 10_000,
};

function byId<T extends HTMLElement>(root: ParentNode, id: string): T {
  const element = root.querySelector<T>(`#${id}`);
  if (!element) {
    throw new Error(`Missing #${id}`);
  }
  return element;
}

const sleep = (ms: number) => new Promise<void>((resolve) => setTimeout(resolve, ms));

export function start(root: ParentNode, options: AppOptions): App {
  const form = byId<HTMLFormElement>(root, "ask-form");
  const input = byId<HTMLTextAreaElement>(root, "question");
  const button = byId<HTMLButtonElement>(root, "ask-button");
  const counter = byId<HTMLElement>(root, "counter");
  const result = byId<HTMLElement>(root, "result");
  const resultBand = byId<HTMLElement>(root, "result-band");
  const statusBadge = byId<HTMLElement>(root, "server-status");
  const examples = root.querySelectorAll<HTMLButtonElement>("[data-example]");

  const delays = { ...DEFAULT_DELAYS, ...options.pollDelayMs };
  const wakeTimeoutMs = options.wakeTimeoutMs ?? 120_000;
  const backgroundPollMs = options.backgroundPollMs ?? 180_000;
  const refreshMs = options.refreshMs ?? 60_000;
  const slowCheckMs = options.slowCheckMs ?? 3_000;
  const call = { baseUrl: options.baseUrl, ...(options.fetch ? { fetch: options.fetch } : {}) };

  let status: ServerStatus | "checking" = "checking";
  /** When the status was last read from the server. */
  let checkedAt = 0;
  /** A status request has been pending for longer than slowCheckMs. */
  let slowCheck = false;
  let polling: Promise<void> | null = null;
  let pollUntil = 0;
  let busy = false;
  let cooldownUntil = 0;
  let stopped = false;
  const timers = new Set<ReturnType<typeof setInterval>>();
  const readyWaiters = new Set<() => void>();

  /**
   * What the corner says. While the page still checks, a slow or failed check is a server waking up
   * (Render holds the first request ~40 s, and its proxy may answer without CORS meanwhile); "Sem
   * conexão" only once the page gives up.
   */
  function renderBadge() {
    const waking =
      (status === "checking" && slowCheck) || (status === "offline" && polling !== null);
    const shown = waking ? "starting" : status;
    statusBadge.dataset.status = shown;
    statusBadge.textContent = STATUS_LABELS[shown];
  }

  function setStatus(next: ServerStatus | "checking") {
    status = next;
    if (next !== "checking") {
      checkedAt = Date.now();
    }
    renderBadge();
    if (next === "ready") {
      for (const wake of readyWaiters) wake();
      readyWaiters.clear();
    }
  }

  /** Checks the status until it is ready or the deadline passes; one loop at a time. */
  function poll(forMs: number): Promise<void> {
    pollUntil = Math.max(pollUntil, Date.now() + forMs);
    if (polling) {
      return polling;
    }
    polling = (async () => {
      try {
        while (!stopped) {
          const slow = setTimeout(() => {
            slowCheck = true;
            renderBadge();
          }, slowCheckMs);
          const next = await fetchStatus(call);
          clearTimeout(slow);
          slowCheck = false;
          if (stopped) return;
          setStatus(next);
          if (next === "ready" || Date.now() >= pollUntil) return;
          await sleep(delays[next]);
        }
      } finally {
        polling = null;
        renderBadge();
      }
    })();
    renderBadge();
    return polling;
  }

  /** A "ready" older than refreshMs may be a server that went back to sleep. */
  function readyIsFresh(): boolean {
    return status === "ready" && Date.now() - checkedAt < refreshMs;
  }

  /** Checks again now, if nothing is checking already. */
  function refresh() {
    if (!stopped && polling === null && document.visibilityState !== "hidden") {
      void poll(backgroundPollMs);
    }
  }

  /** Resolves true once the server is ready, false after the timeout. */
  function waitForReady(timeoutMs: number): Promise<boolean> {
    if (status === "ready") return Promise.resolve(true);
    return new Promise((resolve) => {
      const wake = () => {
        clearTimeout(timer);
        resolve(true);
      };
      const timer = setTimeout(() => {
        readyWaiters.delete(wake);
        resolve(false);
      }, timeoutMs);
      readyWaiters.add(wake);
      void poll(timeoutMs);
    });
  }

  function updateButton() {
    const left = Math.ceil((cooldownUntil - Date.now()) / 1000);
    if (busy) {
      button.disabled = true;
      button.textContent = "Perguntando…";
    } else if (left > 0) {
      button.disabled = true;
      button.textContent = `Aguarde ${formatWait(left)}`;
    } else {
      button.disabled = false;
      button.textContent = "Perguntar";
    }
    for (const example of examples) example.disabled = button.disabled;
  }

  function startCooldown(seconds: number) {
    cooldownUntil = Date.now() + seconds * 1000;
    updateButton();
    const tick = setInterval(() => {
      updateButton();
      if (Date.now() >= cooldownUntil) {
        clearInterval(tick);
        timers.delete(tick);
      }
    }, 1000);
    timers.add(tick);
  }

  function updateCounter() {
    const length = input.value.length;
    counter.textContent = `${length}/${MAX_QUESTION_LENGTH}`;
    counter.classList.toggle("over", length > MAX_QUESTION_LENGTH);
  }

  function show(content: HTMLElement, scroll = false) {
    resultBand.hidden = false;
    result.replaceChildren(content);
    if (scroll) {
      resultBand.scrollIntoView?.({ behavior: "smooth", block: "start" });
    }
  }

  function showLoading(question: string, phase: "waking" | "asking"): () => void {
    const view = renderLoading(question, phase);
    show(view, true);
    const startedAt = Date.now();
    const elapsed = view.querySelector<HTMLElement>("[data-elapsed]");
    const tick = setInterval(() => {
      if (elapsed) elapsed.textContent = formatWait((Date.now() - startedAt) / 1000);
    }, 1000);
    timers.add(tick);
    return () => {
      clearInterval(tick);
      timers.delete(tick);
    };
  }

  function showError(error: AskError) {
    show(renderError(error));
    if (error.retryAfterSeconds !== undefined) {
      startCooldown(error.retryAfterSeconds);
    }
    if (error.kind === "network" || error.code === "UNAVAILABLE") {
      setStatus(error.kind === "network" ? "offline" : "unavailable");
      void poll(backgroundPollMs);
    }
  }

  async function submit(raw: string) {
    const question = raw.trim();
    if (busy || Date.now() < cooldownUntil) return;
    if (question === "" || question.length > MAX_QUESTION_LENGTH) {
      input.focus();
      show(
        renderError({
          kind: "api",
          code: "INVALID_QUESTION",
          message:
            question === ""
              ? "Escreva uma pergunta."
              : `Use até ${MAX_QUESTION_LENGTH} caracteres.`,
        }),
      );
      return;
    }
    busy = true;
    updateButton();
    rememberInUrl(question);
    try {
      // A worker that failed to start is retried by the next question, so only a server that is
      // asleep or still starting is worth waiting for.
      if (status === "ready" && !readyIsFresh()) {
        setStatus("checking");
      }
      if (status === "checking" || status === "starting" || status === "offline") {
        const stopWaking = showLoading(question, "waking");
        const ready = await waitForReady(wakeTimeoutMs);
        stopWaking();
        if (!ready) {
          showError({
            kind: "network",
            code: "NETWORK",
            message: "O servidor não acordou a tempo.",
          });
          return;
        }
      }
      const stopAsking = showLoading(question, "asking");
      const outcome = await ask(question, call);
      stopAsking();
      if (stopped) return;
      if (outcome.ok) {
        show(renderAnswer(question, outcome.response));
      } else {
        showError(outcome.error);
      }
    } finally {
      busy = false;
      updateButton();
    }
  }

  function rememberInUrl(question: string) {
    try {
      const url = new URL(window.location.href);
      url.searchParams.set("q", question);
      window.history.replaceState(null, "", url);
    } catch {
      // Not worth failing a question over.
    }
  }

  form.addEventListener("submit", (event) => {
    event.preventDefault();
    void submit(input.value);
  });
  input.addEventListener("input", updateCounter);
  input.addEventListener("keydown", (event) => {
    if (event.key === "Enter" && !event.shiftKey && !event.isComposing) {
      event.preventDefault();
      form.requestSubmit();
    }
  });
  for (const example of examples) {
    example.addEventListener("click", () => {
      input.value = example.dataset.example ?? example.textContent ?? "";
      updateCounter();
      void submit(input.value);
    });
  }

  // A shared link (?q=...) fills the box but never asks by itself: each question spends the budget.
  const shared = new URLSearchParams(window.location.search).get("q");
  if (shared) {
    input.value = shared.slice(0, MAX_QUESTION_LENGTH);
  }
  setStatus("checking");
  updateCounter();
  updateButton();
  // The first request wakes Render up while the visitor is still typing. Then a visible page checks
  // again every refreshMs and when it comes back into view; a hidden one lets the server sleep.
  void poll(backgroundPollMs);
  const refresher = setInterval(refresh, refreshMs);
  timers.add(refresher);
  document.addEventListener("visibilitychange", refresh);

  return {
    submit,
    status: () => status,
    stop() {
      stopped = true;
      document.removeEventListener("visibilitychange", refresh);
      for (const timer of timers) clearInterval(timer);
      timers.clear();
    },
  };
}
