import { describe, expect, it } from "vitest";

import { formatLocalDate, parseUtcDate } from "./dateTime";

describe("parseUtcDate", () => {
  it("treats a timezone-less timestamp as UTC by appending Z", () => {
    const date = parseUtcDate("2026-03-05T10:30:00");
    expect(date.toISOString()).toBe("2026-03-05T10:30:00.000Z");
  });

  it("passes through a timestamp that already ends with Z", () => {
    const date = parseUtcDate("2026-03-05T10:30:00Z");
    expect(date.toISOString()).toBe("2026-03-05T10:30:00.000Z");
  });

  it("preserves an explicit timezone offset", () => {
    const date = parseUtcDate("2026-03-05T10:30:00+02:00");
    expect(date.toISOString()).toBe("2026-03-05T08:30:00.000Z");
  });

  it("accepts a colon-less offset like +0200", () => {
    const date = parseUtcDate("2026-03-05T10:30:00+0200");
    expect(date.toISOString()).toBe("2026-03-05T08:30:00.000Z");
  });

  it("trims surrounding whitespace", () => {
    const date = parseUtcDate("  2026-03-05T10:30:00  ");
    expect(date.toISOString()).toBe("2026-03-05T10:30:00.000Z");
  });

  it("returns an Invalid Date for unparseable input", () => {
    expect(parseUtcDate("not-a-date").getTime()).toBeNaN();
  });
});

describe("formatLocalDate", () => {
  it("formats as YYYY-MM-DD with zero-padded values", () => {
    expect(formatLocalDate(new Date("2026-03-05T10:30:00Z"))).toBe("2026-03-05");
  });

  it("pads single-digit month and day", () => {
    expect(formatLocalDate(new Date("2026-01-09T00:00:00Z"))).toBe("2026-01-09");
  });
});
