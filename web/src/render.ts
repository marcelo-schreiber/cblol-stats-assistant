/**
 * The result area. Everything the API returns (the answer, the SQL, the rows) was written by an LLM
 * and may hold anything, so it only ever reaches the page as text: textContent, never innerHTML.
 */
import type { AnswerData, AskError, AskResponse } from "./api";
import { formatCell, formatWait, isNumericColumn, plural } from "./format";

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
      h("th", { class: numeric[i] ? "num" : "", text: column, attrs: { scope: "col" } }),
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

function copyButton(text: string): HTMLElement {
  const button = h("button", {
    class: "btn btn-outline btn-sm",
    text: "Copiar",
    attrs: { type: "button" },
  });
  button.addEventListener("click", async () => {
    try {
      await navigator.clipboard.writeText(text);
      button.textContent = "Copiado";
    } catch {
      button.textContent = "Não deu";
    }
    setTimeout(() => (button.textContent = "Copiar"), 1500);
  });
  return button;
}

/** The answer, its rows, what limits cut, the assumptions and the SQL. */
export function renderAnswer(question: string, response: AskResponse): HTMLElement {
  const rows = response.data?.rows.length ?? 0;
  const parts: Child[] = [
    h("span", { class: "eyebrow-tag", text: "Resposta" }),
    h("h2", { class: "result-question", text: question }),
    h("p", { class: "result-answer", text: response.answer }),
  ];
  if (response.notes.length > 0) {
    parts.push(
      h("ul", { class: "result-notes" }, ...response.notes.map((note) => h("li", { text: note }))),
    );
  }
  if (response.data && response.data.columns.length > 0) {
    parts.push(
      h(
        "div",
        { class: "result-data" },
        h("p", { class: "mono-label muted", text: plural(rows, "linha", "linhas") }),
        rows > 0 ? renderTable(response.data) : h("p", { class: "muted", text: "Nenhuma linha." }),
      ),
    );
  }
  if (response.assumptions.length > 0) {
    parts.push(
      disclosure(
        `Suposições (${response.assumptions.length})`,
        h("ul", { class: "assumptions" }, ...response.assumptions.map((a) => h("li", { text: a }))),
      ),
    );
  }
  if (response.sql) {
    parts.push(
      disclosure(
        "SQL",
        h(
          "div",
          { class: "code-block" },
          h(
            "div",
            { class: "code-block-bar" },
            h("span", { class: "mono-label", text: "DuckDB" }),
            copyButton(response.sql),
          ),
          h("pre", {}, h("code", { text: response.sql })),
        ),
      ),
    );
  }
  return h("article", { class: "result", attrs: { "aria-live": "polite" } }, ...parts);
}

/** What the user can do about each error, besides the API's own message. */
export function errorHint(error: AskError): string | null {
  switch (error.code) {
    case "NO_VALID_SQL":
      return "Tente reformular a pergunta, dizendo o split, o ano ou o nome do time ou jogador.";
    case "INVALID_QUESTION":
      return `Escreva uma pergunta de até 500 caracteres.`;
    case "DAILY_LIMIT":
      return "O limite diário volta à meia-noite UTC (21h em Brasília).";
    case "TIMEOUT":
      return "Perguntas mais simples ou com um período menor costumam ser mais rápidas.";
    case "NETWORK":
      return "A página tenta de novo sozinha quando o servidor voltar.";
    default:
      return null;
  }
}

const ERROR_TITLES: Record<string, string> = {
  RATE_LIMITED: "Muitas perguntas seguidas",
  DAILY_LIMIT: "Limite diário atingido",
  NO_VALID_SQL: "Não consegui montar a consulta",
  BUSY: "Servidor ocupado",
  UNAVAILABLE: "Serviço indisponível",
  TIMEOUT: "Demorou demais",
  NETWORK: "Sem conexão com o servidor",
  BAD_RESPONSE: "Resposta inesperada",
  INVALID_QUESTION: "Pergunta inválida",
  ORIGIN_NOT_ALLOWED: "Origem não permitida",
};

export function renderError(question: string, error: AskError): HTMLElement {
  const hint = errorHint(error);
  const wait =
    error.retryAfterSeconds !== undefined
      ? h("p", {
          class: "mono-label result-wait",
          text: `Dá para tentar de novo em ${formatWait(error.retryAfterSeconds)}`,
        })
      : null;
  return h(
    "article",
    { class: "result result-error", attrs: { role: "alert" } },
    h("span", { class: "eyebrow-tag", text: error.code.replaceAll("_", " ") }),
    h("h2", { class: "result-question", text: ERROR_TITLES[error.code] ?? "Algo deu errado" }),
    h("p", { class: "result-answer", text: error.message }),
    hint ? h("p", { class: "muted", text: hint }) : null,
    wait,
    h("p", { class: "mono-label muted", text: `Pergunta: ${question}` }),
  );
}

/** While the question runs: what is happening, and for how long. */
export function renderLoading(question: string, phase: "waking" | "asking"): HTMLElement {
  const text =
    phase === "waking"
      ? "O servidor estava dormindo e está acordando (plano gratuito: até 1 minuto). A pergunta sai assim que ele estiver pronto."
      : "O LLM escreve o SQL, o banco roda a consulta e o LLM redige a resposta. Costuma levar de 5 a 20 s.";
  return h(
    "article",
    { class: "result result-loading", attrs: { "aria-busy": "true" } },
    h("span", { class: "eyebrow-tag", text: phase === "waking" ? "Acordando" : "Pensando" }),
    h("h2", { class: "result-question", text: question }),
    h("div", { class: "loading-bar", attrs: { "aria-hidden": "true" } }, h("span")),
    h("p", { class: "muted", text }),
    h("p", { class: "mono-label muted", attrs: { "data-elapsed": "" }, text: "0 s" }),
  );
}
