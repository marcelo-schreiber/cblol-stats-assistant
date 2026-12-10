import { defineConfig } from "vitest/config";

// Locally the API runs on :8080 (cd api && ./mvnw spring-boot:run): the dev server forwards /api
// to it, so the browser sees one origin. The proxy drops the browser's Origin header
// (http://localhost:5173), which the API would refuse: to the API the call is same-origin, like
// curl. The deployed site calls the API directly (VITE_API_URL, see src/config.ts), allowed by the
// API's api.cors.allowed-origins.
export default defineConfig({
  server: {
    port: 5173,
    proxy: {
      "/api": {
        target: process.env.CBLOLZ_DEV_API ?? "http://localhost:8080",
        configure: (proxy) => {
          proxy.on("proxyReq", (request) => request.removeHeader("origin"));
        },
      },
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
