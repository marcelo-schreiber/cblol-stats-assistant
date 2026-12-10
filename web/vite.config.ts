import { defineConfig } from "vitest/config";

// Locally the API runs on :8080 (cd api && ./mvnw spring-boot:run): the dev server forwards /api
// to it, so the browser sees one origin and no CORS. The deployed site calls the API directly
// (VITE_API_URL, see src/config.ts), allowed by the API's api.cors.allowed-origins.
export default defineConfig({
  server: {
    port: 5173,
    proxy: {
      "/api": process.env.CBLOLZ_DEV_API ?? "http://localhost:8080",
    },
  },
  build: {
    target: "es2022",
    // Small app: one CSS and one JS file, fonts hashed in assets/.
    assetsInlineLimit: 0,
  },
  test: {
    environment: "happy-dom",
    include: ["src/**/*.test.ts"],
  },
});
