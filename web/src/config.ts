/**
 * Where the API lives. In development it is empty: the Vite dev server forwards /api to the local
 * app (vite.config.ts). The built site calls Render directly, which allows this site's origin
 * (api.cors.allowed-origins). VITE_API_URL, set at build time on Netlify, overrides it.
 */
export const API_URL: string = (
  import.meta.env.VITE_API_URL ?? (import.meta.env.PROD ? "https://cblolz.onrender.com" : "")
).replace(/\/+$/, "");

/** The API refuses longer questions (llm.max-question-length). */
export const MAX_QUESTION_LENGTH = 500;
