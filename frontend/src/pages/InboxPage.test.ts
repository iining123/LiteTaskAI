import { describe, expect, it } from "vitest";

import { errorMessage, formatRelativeTime } from "./InboxPage";

const MINUTE_MS = 60 * 1000;
const HOUR_MS = 60 * MINUTE_MS;

describe("formatRelativeTime", () => {
  it("returns an empty string for unparseable input", () => {
    expect(formatRelativeTime("not-a-timestamp")).toBe("");
  });

  it("formats a timestamp from three hours ago", () => {
    const value = new Date(Date.now() - 3 * HOUR_MS).toISOString();
    expect(formatRelativeTime(value)).toBe("3 hours ago");
  });

  it("formats a recent timestamp in seconds", () => {
    const value = new Date(Date.now() - 45_000).toISOString();
    expect(formatRelativeTime(value)).toBe("45 seconds ago");
  });

  it("formats a near-future timestamp", () => {
    const value = new Date(Date.now() + 30_000).toISOString();
    expect(formatRelativeTime(value)).toBe("in 30 seconds");
  });
});

describe("errorMessage", () => {
  it("returns the error message when available", () => {
    expect(errorMessage(new Error("boom"), "fallback")).toBe("boom");
  });

  it("falls back when the error message is empty", () => {
    expect(errorMessage(new Error(""), "fallback")).toBe("fallback");
  });

  it("falls back for non-Error values", () => {
    expect(errorMessage("oops", "fallback")).toBe("fallback");
    expect(errorMessage(undefined, "fallback")).toBe("fallback");
  });
});
