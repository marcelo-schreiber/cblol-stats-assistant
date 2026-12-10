/**
 * The result area. Everything the API returns (the answer, the SQL, the rows) was written by an LLM
 * and may hold anything, so it only ever reaches the page as text: textContent, never innerHTML.
 */
import type { AnswerData, AnswerItem, AskError, AskResponse } from "./api";
import { columnLabel, formatCell, formatWait, isNumericColumn } from "./format";

type Child = Node | string | null | undefined | false;

/** A new element with classes, text-only children and plain attributes. */
export function h(
  tag: string,
  props: { class?: string; text?: string; attrs?: Record<string, string> } = {},
  ...children: Child[]
): HTMLElement {
  const element = document.createElement(tag);
  if (props.class) {
    element.className = props.class;
  }
  if (props.text !== undefined) {
    element.textContent = props.text;
  }
  for (const [name, value] of Object.entries(props.attrs ?? {})) {
    element.setAttribute(name, value);
  }
  for (const child of children) {
    if (child === null || child === undefined || child === false) {
      continue;
    }
    element.append(typeof child === "string" ? document.createTextNode(child) : child);
  }
  return element;
}

export function renderTable(data: AnswerData): HTMLElement {
  const numeric = data.columns.map((_, i) => isNumericColumn(data.rows, i));
  const head = h(
    "tr",
    {},
    ...data.columns.map((column, i) =>
      h("th", {
        class: numeric[i] ? "num" : "",
        text: columnLabel(column),
        attrs: { scope: "col" },
      }),
    ),
  );
  const body = data.rows.map((row) =>
    h(
      "tr",
      {},
      ...data.columns.map((_, i) =>
        h("td", { class: numeric[i] ? "num" : "", text: formatCell(row[i]) }),
      ),
    ),
  );
  return h(
    "div",
    { class: "table-wrap", attrs: { tabindex: "0", role: "region", "aria-label": "Dados" } },
    h("table", { class: "data-table" }, h("thead", {}, head), h("tbody", {}, ...body)),
  );
}

function disclosure(label: string, content: Node, open = false): HTMLElement {
  const details = h(
    "details",
    { class: "disclosure" },
    h("summary", { class: "mono-label", text: label }),
    h("div", { class: "disclosure-body" }, content),
  );
  (details as HTMLDetailsElement).open = open;
  return details;
}

/** A list answer: one line per item, the name on the left and its number on the right. */
function renderItems(items: AnswerItem[]): HTMLElement {
  return h(
    "ol",
    { class: "answer-list" },
    ...items.map((item) =>
      h(
        "li",
        {},
        h("span", { class: "answer-label", text: item.label }),
        item.value ? h("span", { class: "answer-value", text: item.value }) : null,
      ),
    ),
  );
}

/** The answer (a text, or a sentence and a list), its rows, what limits cut and the assumptions. */
export function renderAnswer(question: string, response: AskResponse): HTMLElement {
  const parts: Child[] = [
    h("h2", { class: "result-question", text: question }),
    h("p", { class: "result-answer", text: response.answer }),
  ];
  if (response.items.length > 0) {
    parts.push(renderItems(response.items));
  }
  if (response.notes.length > 0) {
    parts.push(
      h("ul", { class: "result-notes" }, ...response.notes.map((note) => h("li", { text: note }))),
    );
  }
  if (response.data && response.data.columns.length > 0 && response.data.rows.length > 0) {
    parts.push(h("div", { class: "result-data" }, renderTable(response.data)));
  }
  if (response.assumptions.length > 0) {
    parts.push(
      disclosure(
        "Suposições",
        h("ul", { class: "assumptions" }, ...response.assumptions.map((a) => h("li", { text: a }))),
      ),
    );
  }
  return h("article", { class: "result", attrs: { "aria-live": "polite" } }, ...parts);
}

const ERROR_TITLES: Record<string, string> = {
  RATE_LIMITED: "Muitas perguntas seguidas",
  DAILY_LIMIT: "Limite diário atingido",
  NO_VALID_SQL: "Não consegui responder",
  BUSY: "Servidor ocupado",
  UNAVAILABLE: "Indisponível",
  TIMEOUT: "Demorou demais",
  NETWORK: "Sem conexão",
  BAD_RESPONSE: "Resposta inesperada",
  INVALID_QUESTION: "Pergunta inválida",
};

export function renderError(error: AskError): HTMLElement {
  return h(
    "article",
    { class: "result result-error", attrs: { role: "alert" } },
    h("h2", { class: "result-question", text: ERROR_TITLES[error.code] ?? "Algo deu errado" }),
    h("p", { class: "result-answer", text: error.message }),
    error.retryAfterSeconds !== undefined
      ? h("p", {
          class: "mono-label result-wait",
          text: `Tente de novo em ${formatWait(error.retryAfterSeconds)}`,
        })
      : null,
  );
}

/** While the question runs, with the time so far. */
export function renderLoading(question: string, phase: "waking" | "asking"): HTMLElement {
  return h(
    "article",
    { class: "result result-loading", attrs: { "aria-busy": "true" } },
    h("h2", { class: "result-question", text: question }),
    h("div", { class: "loading-bar", attrs: { "aria-hidden": "true" } }, h("span")),
    h("p", {
      class: "mono-label muted",
      text: phase === "waking" ? "Acordando o servidor (até 1 min)" : "Consultando",
    }),
    h("p", { class: "mono-label muted", attrs: { "data-elapsed": "" }, text: "0 s" }),
  );
}
