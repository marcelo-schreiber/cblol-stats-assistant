/**
 * Whether the server would answer a question now. Render's free plan sleeps after 15 min without
 * requests and its worker can be restarting, so the page keeps one view of the server here: the
 * last status read, when, and whether a check is under way. What the corner shows is a pure function
 * of that state ({@link badgeFor}).
 */
import { fetchStatus, type CallOptions, type ServerStatus } from "./api";

export type ShownStatus = ServerStatus | "checking";

/** Everything the monitor knows, in one place. */
export interface MonitorState {
  status: ShownStatus;
  /** When the status was last read from the server (ms since the epoch). */
  checkedAt: number;
  /** A status request has been pending for longer than slowCheckMs. */
  slowCheck: boolean;
  /** A polling loop is running. */
  polling: boolean;
}

/**
 * What the corner says. While the page still checks, a slow or failed check is a server waking up
 * (Render holds the first request ~40 s, and its proxy may answer without CORS meanwhile); "Sem
 * conexão" only once the page gives up.
 */
export function badgeFor(state: MonitorState): ShownStatus {
  const waking =
    (state.status === "checking" && state.slowCheck) ||
    (state.status === "offline" && state.polling);
  return waking ? "starting" : state.status;
}

export interface MonitorOptions {
  call: CallOptions;
  /** Between status checks, by the last status seen. */
  delays: Record<ServerStatus, number>;
  /** A status check slower than this means the server is waking up. */
  slowCheckMs: number;
  /** How old a "ready" may be before it is checked again. */
  refreshMs: number;
  /** Called whenever the state changes. */
  onChange: (state: MonitorState) => void;
}

export interface ServerMonitor {
  state(): MonitorState;
  /** Sets the status (from a question's outcome, or "checking" to force a new check). */
  set(next: ShownStatus): void;
  /** Checks until ready or {@code forMs} passes; one loop at a time, extended by later calls. */
  poll(forMs: number): Promise<void>;
  /** A "ready" younger than refreshMs: a server that may have gone back to sleep is not. */
  readyIsFresh(): boolean;
  /** Resolves true once the server is ready, false after the timeout. */
  waitForReady(timeoutMs: number): Promise<boolean>;
  stop(): void;
}

const sleep = (ms: number) => new Promise<void>((resolve) => setTimeout(resolve, ms));

export function createServerMonitor(options: MonitorOptions): ServerMonitor {
  const state: MonitorState = {
    status: "checking",
    checkedAt: 0,
    slowCheck: false,
    polling: false,
  };
  let loop: Promise<void> | null = null;
  let pollUntil = 0;
  let stopped = false;
  const readyWaiters = new Set<() => void>();

  const changed = () => options.onChange({ ...state });

  function set(next: ShownStatus) {
    state.status = next;
    if (next !== "checking") {
      state.checkedAt = Date.now();
    }
    changed();
    if (next === "ready") {
      for (const wake of readyWaiters) wake();
      readyWaiters.clear();
    }
  }

  function poll(forMs: number): Promise<void> {
    pollUntil = Math.max(pollUntil, Date.now() + forMs);
    if (loop) {
      return loop;
    }
    state.polling = true;
    loop = (async () => {
      try {
        while (!stopped) {
          const slow = setTimeout(() => {
            state.slowCheck = true;
            changed();
          }, options.slowCheckMs);
          const next = await fetchStatus(options.call);
          clearTimeout(slow);
          state.slowCheck = false;
          if (stopped) return;
          set(next);
          if (next === "ready" || Date.now() >= pollUntil) return;
          await sleep(options.delays[next]);
        }
      } finally {
        loop = null;
        state.polling = false;
        changed();
      }
    })();
    changed();
    return loop;
  }

  function waitForReady(timeoutMs: number): Promise<boolean> {
    if (state.status === "ready") return Promise.resolve(true);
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

  return {
    state: () => ({ ...state }),
    set,
    poll,
    readyIsFresh: () =>
      state.status === "ready" && Date.now() - state.checkedAt < options.refreshMs,
    waitForReady,
    stop() {
      stopped = true;
    },
  };
}
