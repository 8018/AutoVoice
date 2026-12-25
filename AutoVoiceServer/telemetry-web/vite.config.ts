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
      // Legacy v1 modules remain in the tree (and keep their old unit tests) but are no longer
      // reachable from the v2 App; do not count dead UI code against the v2 coverage gate.
      exclude: [
        "src/main.tsx",
        "src/api.ts",
        "src/qualityApi.ts",
        "src/qualityLabels.ts",
        "src/stages.ts",
        "src/types.ts",
        "src/useQuality.ts",
        "src/components/NavigationCall.tsx",
        "src/components/NavigationStats.tsx",
        "src/components/QualityDrilldown.tsx",
        "src/components/QualityOverview.tsx",
        "src/components/Timeline.tsx",
        "src/test/**",
      ],
      thresholds: { lines: 80, statements: 80, branches: 70, functions: 80 },
    },
  },
});
