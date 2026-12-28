import { defineConfig } from "vitest/config";
import react from "@vitejs/plugin-react";

// The API runs on 8817 in local development (see scripts/dev-up.ps1). Requests are proxied so the
// session and CSRF cookies stay same-origin, exactly as behind nginx in Docker Compose.
const api = process.env.LEDGER_API_URL ?? "http://localhost:8817";

export default defineConfig({
  plugins: [react()],
  server: {
    port: 5817,
    strictPort: true,
    proxy: {
      "/api": { target: api, changeOrigin: false },
      "/v3": { target: api, changeOrigin: false },
      "/swagger-ui": { target: api, changeOrigin: false },
      "/actuator": { target: api, changeOrigin: false },
    },
  },
  preview: {
    port: 4817,
    strictPort: true,
    proxy: {
      "/api": { target: api, changeOrigin: false },
    },
  },
  build: {
    sourcemap: false,
    target: "es2022",
  },
  test: {
    include: ["src/**/*.test.ts"],
    environment: "node",
  },
});
