import { defineConfig } from "vitest/config";
import react from "@vitejs/plugin-react";

export default defineConfig({
  plugins: [react()],
  test: {
    // Match GitLab CI to avoid UI test timeouts under parallel load.
    pool: "threads",
    maxWorkers: 1,
    fileParallelism: false,
    environment: "jsdom",
    globals: true,
    setupFiles: ["./src/test/setup.ts"],
    include: ["src/**/*.{test,spec}.{ts,tsx}"],
    env: { TZ: "UTC" },
  },
});
