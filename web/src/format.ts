/** How values of the API reach the screen: always as plain text. */

const NUMBER = new Intl.NumberFormat("pt-BR", { maximumFractionDigits: 2, useGrouping: false });

/** A cell of the result table. Years and ids stay without thousands separators. */
export function formatCell(value: unknown): string {
  if (value === null || value === undefined) {
    return "—";
  }
  if (typeof value === "number") {
    return Number.isFinite(value) ? NUMBER.format(value) : String(value);
  }
  if (typeof value === "boolean") {
    return value ? "sim" : "não";
  }
  if (typeof value === "string") {
    return value;
  }
  if (Array.isArray(value)) {
    return value.map(formatCell).join(", ");
  }
  return JSON.stringify(value);
}

/** A column name as a header: the model is asked for Portuguese names, this covers snake_case. */
export function columnLabel(name: string): string {
  return name.replace(/_+/g, " ").trim() || name;
}

/** A column whose every value is a number (nulls aside) is aligned to the right. */
export function isNumericColumn(rows: unknown[][], index: number): boolean {
  let seen = false;
  for (const row of rows) {
    const value = row[index];
    if (value === null || value === undefined) {
      continue;
    }
    if (typeof value !== "number") {
      return false;
    }
    seen = true;
  }
  return seen;
}

/** 42 → "42 s", 95 → "1 min 35 s", 7200 → "2 h". */
export function formatWait(totalSeconds: number): string {
  const seconds = Math.max(0, Math.ceil(totalSeconds));
  if (seconds < 60) {
    return `${seconds} s`;
  }
  if (seconds < 3600) {
    const m = Math.floor(seconds / 60);
    const s = seconds % 60;
    return s === 0 ? `${m} min` : `${m} min ${s} s`;
  }
  const h = Math.floor(seconds / 3600);
  const m = Math.floor((seconds % 3600) / 60);
  return m === 0 ? `${h} h` : `${h} h ${m} min`;
}
