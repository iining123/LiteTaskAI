import { describe, expect, it } from "vitest";

import { API_BASE_URL, API_ORIGIN } from "./api";

describe("API endpoint configuration", () => {
  it("exposes a non-empty origin without a trailing slash", () => {
    expect(API_ORIGIN).toBeTruthy();
    expect(API_ORIGIN.endsWith("/")).toBe(false);
  });

  it("builds the base URL from the origin plus /api/v1", () => {
    expect(API_BASE_URL).toBe(`${API_ORIGIN}/api/v1`);
  });

  it("falls back to the local dev backend when VITE_API_ORIGIN is unset", () => {
    expect(import.meta.env.VITE_API_ORIGIN).toBeUndefined();
    expect(API_ORIGIN).toBe("http://localhost:8080");
  });
});
