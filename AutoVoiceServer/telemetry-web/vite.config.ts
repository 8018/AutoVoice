/// <reference types="vitest/config" />
import { defineConfig } from "vite";
import react from "@vitejs/plugin-react";

export default defineConfig({
  plugins: [react()],
  // base "./"：产物由 Spring Boot 托管在 /telemetry/ 子路径，资源引用须相对，
  // 否则 index.html 里的 /assets/* 会解析到站点根，404 白屏
  base: "./",
  server: { proxy: { "/api": "http://127.0.0.1:8080" } },
  build: {
    outDir: "../telemetry/build/generated-web-resources/static/telemetry",
    emptyOutDir: true,
  },
  test: {
    environment: "jsdom",
    setupFiles: ["./src/testSetup.ts"],
    clearMocks: true,
    coverage: {
      exclude: [
        "src/main.tsx",
        "src/test/**",
        "src/testSetup.ts",
        "src/**/*.test.{ts,tsx}",
        "src/**/*.spec.{ts,tsx}",
      ],
      thresholds: { lines: 80, statements: 80, branches: 70, functions: 80 },
    },
  },
});
