import { describe, expect, it } from "vitest";
import { buttonFor } from "./app";
import { badgeFor, type MonitorState } from "./server";

const state = (overrides: Partial<MonitorState>): MonitorState => ({
  status: "checking",
  checkedAt: 0,
  slowCheck: false,
  polling: false,
  ...overrides,
});

describe("what the corner shows", () => {
  it("is the status read, once there is one", () => {
    expect(badgeFor(state({ status: "ready" }))).toBe("ready");
    expect(badgeFor(state({ status: "unavailable", polling: true }))).toBe("unavailable");
  });

  it("is waking up while the first check is slow, not before", () => {
    expect(badgeFor(state({ status: "checking" }))).toBe("checking");
    expect(badgeFor(state({ status: "checking", slowCheck: true }))).toBe("starting");
  });

  it("is waking up while a failed check is still retried, offline once the page gives up", () => {
    expect(badgeFor(state({ status: "offline", polling: true }))).toBe("starting");
    expect(badgeFor(state({ status: "offline", polling: false }))).toBe("offline");
  });
});

describe("the ask button", () => {
  it("is off while asking or while the API asked to wait, on otherwise", () => {
    expect(buttonFor(true, 0)).toEqual({ disabled: true, label: "Perguntando…" });
    expect(buttonFor(false, 5).disabled).toBe(true);
    expect(buttonFor(false, 5).label).toMatch(/^Aguarde /);
    expect(buttonFor(false, 0)).toEqual({ disabled: false, label: "Perguntar" });
  });
});
