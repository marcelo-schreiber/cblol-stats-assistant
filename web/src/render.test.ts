import { describe, expect, it } from "vitest";
import type { AskResponse } from "./api";
import { columnLabel, formatCell, formatWait, isNumericColumn } from "./format";
import { renderAnswer, renderError } from "./render";

const HOSTILE = '<img src=x onerror="alert(1)"><script>alert(2)</script>';

function answer(overrides: Partial<AskResponse> = {}): AskResponse {
  return {
    answer: "Disamis, com 7.",
    items: [],
    assumptions: ["Considerei os playoffs."],
    data: { columns: ["player", "first_bloods"], rows: [["Disamis", 7]] },
    notes: [],
    ...overrides,
  };
}

describe("renderAnswer", () => {
  it("shows the answer, the rows and the assumptions, never SQL", () => {
    const view = renderAnswer("Quem?", answer());

    expect(view.querySelector(".result-question")?.textContent).toBe("Quem?");
    expect(view.querySelector(".result-answer")?.textContent).toBe("Disamis, com 7.");
    expect([...view.querySelectorAll("th")].map((th) => th.textContent)).toEqual([
      "player",
      "first bloods",
    ]);
    expect([...view.querySelectorAll("td")].map((td) => td.textContent)).toEqual(["Disamis", "7"]);
    expect(view.querySelector("td:last-child")?.className).toBe("num");
    expect(view.querySelector("summary")?.textContent).toBe("Suposições");
    expect(view.querySelector("code")).toBeNull();
    expect(view.querySelector(".answer-list")).toBeNull();
  });

  it("shows a list answer as numbered lines of name and value", () => {
    const view = renderAnswer(
      "Top 2?",
      answer({
        answer: "Os 2 com mais first bloods:",
        items: [
          { label: "Disamis", value: "7" },
          { label: "Tinowns", value: "" },
        ],
      }),
    );

    const lines = [...view.querySelectorAll(".answer-list li")];
    expect(lines).toHaveLength(2);
    expect(lines[0]!.querySelector(".answer-label")?.textContent).toBe("Disamis");
    expect(lines[0]!.querySelector(".answer-value")?.textContent).toBe("7");
    expect(lines[1]!.querySelector(".answer-value")).toBeNull();
  });

  it("never turns what the LLM wrote into HTML", () => {
    const view = renderAnswer(
      HOSTILE,
      answer({
        answer: HOSTILE,
        items: [{ label: HOSTILE, value: HOSTILE }],
        assumptions: [HOSTILE],
        notes: [HOSTILE],
        data: { columns: [HOSTILE], rows: [[HOSTILE]] },
      }),
    );

    expect(view.querySelector("img")).toBeNull();
    expect(view.querySelector("script")).toBeNull();
    expect(view.querySelector(".result-answer")?.textContent).toBe(HOSTILE);
    expect(view.querySelector("td")?.textContent).toBe(HOSTILE);
    expect(view.querySelector(".answer-label")?.textContent).toBe(HOSTILE);
  });

  it("leaves out what the API did not send", () => {
    const view = renderAnswer("2024?", answer({ data: null, assumptions: [] }));

    expect(view.querySelector("table")).toBeNull();
    expect(view.querySelector("details")).toBeNull();
  });

  it("shows what a limit cut from the result", () => {
    const view = renderAnswer(
      "Todos?",
      answer({ notes: ["Mostrando só as 50 primeiras linhas."] }),
    );

    expect(view.querySelector(".result-notes")?.textContent).toContain("50 primeiras");
  });

  it("shows no table when the query returned no rows", () => {
    const view = renderAnswer("x", answer({ data: { columns: ["n"], rows: [] } }));

    expect(view.querySelector("table")).toBeNull();
  });
});

describe("renderError", () => {
  it("shows the API's message and how long to wait", () => {
    const view = renderError({
      kind: "api",
      code: "DAILY_LIMIT",
      message: "O limite diário acabou.",
      status: 429,
      retryAfterSeconds: 3700,
    });

    expect(view.getAttribute("role")).toBe("alert");
    expect(view.textContent).toContain("Limite diário atingido");
    expect(view.textContent).toContain("O limite diário acabou.");
    expect(view.textContent).toContain("1 h 1 min");
  });

  it("keeps the API's message as text", () => {
    const view = renderError({ kind: "api", code: "X", message: HOSTILE });

    expect(view.querySelector("img")).toBeNull();
    expect(view.textContent).toContain("Algo deu errado");
  });
});

describe("format", () => {
  it("turns snake_case column names into words", () => {
    expect(columnLabel("avg_kill_participation")).toBe("avg kill participation");
    expect(columnLabel("Participação média")).toBe("Participação média");
    expect(columnLabel("_")).toBe("_");
  });

  it("writes cells in Portuguese, without thousands separators", () => {
    expect(formatCell(2025)).toBe("2025");
    expect(formatCell(52.345)).toBe("52,35");
    expect(formatCell(null)).toBe("—");
    expect(formatCell(true)).toBe("sim");
    expect(formatCell(["Ahri", "Azir"])).toBe("Ahri, Azir");
    expect(formatCell({ a: 1 })).toBe('{"a":1}');
  });

  it("aligns only all-number columns", () => {
    const rows = [
      [1, "a", null],
      [null, "b", null],
    ];
    expect(isNumericColumn(rows, 0)).toBe(true);
    expect(isNumericColumn(rows, 1)).toBe(false);
    expect(isNumericColumn(rows, 2)).toBe(false);
  });

  it("writes waits for people", () => {
    expect(formatWait(42)).toBe("42 s");
    expect(formatWait(60)).toBe("1 min");
    expect(formatWait(95)).toBe("1 min 35 s");
    expect(formatWait(7200)).toBe("2 h");
  });
});
