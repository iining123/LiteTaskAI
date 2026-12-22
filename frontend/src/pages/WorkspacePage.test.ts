import { describe, expect, it } from "vitest";

import {
  formatDate,
  initials,
  projectIdentifierFromName,
} from "./WorkspacePage";

describe("projectIdentifierFromName", () => {
  it("builds an identifier from the words of a name", () => {
    expect(projectIdentifierFromName("My Project")).toMatch(/^MP\d{2}$/);
    expect(projectIdentifierFromName("API Integration Tool")).toMatch(
      /^AIT\d{2}$/
    );
  });

  it("caps the identifier at six characters", () => {
    expect(projectIdentifierFromName("One Two Three Four Five Six")).toMatch(
      /^OTTFFS\d{2}$/
    );
  });

  it("strips non-alphanumeric characters", () => {
    expect(projectIdentifierFromName("Front-End@ 2026")).toMatch(/^F2\d{2}$/);
  });

  it("falls back to PRJ for empty or symbol-only names", () => {
    expect(projectIdentifierFromName("")).toMatch(/^PRJ\d{2}$/);
    expect(projectIdentifierFromName("   ")).toMatch(/^PRJ\d{2}$/);
    expect(projectIdentifierFromName("!!!")).toMatch(/^PRJ\d{2}$/);
    expect(projectIdentifierFromName(undefined)).toMatch(/^PRJ\d{2}$/);
  });

  it("produces a two-digit numeric suffix", () => {
    const identifier = projectIdentifierFromName("Alpha");
    expect(identifier).toMatch(/^A\d{2}$/);
    const suffix = Number(identifier.slice(1));
    expect(suffix).toBeGreaterThanOrEqual(10);
    expect(suffix).toBeLessThanOrEqual(99);
  });
});

describe("initials", () => {
  it("builds a monogram from a name", () => {
    expect(initials("Jane Roe")).toBe("JR");
    expect(initials("a.b@example.com")).toBe("AB");
  });

  it("falls back to LT for empty values", () => {
    expect(initials("")).toBe("LT");
    expect(initials(undefined)).toBe("LT");
  });
});

describe("formatDate", () => {
  it("formats a UTC timestamp as a short English date", () => {
    expect(formatDate("2026-03-05T10:00:00")).toBe("Mar 5, 2026");
  });

  it("returns 'No date' when absent", () => {
    expect(formatDate(undefined)).toBe("No date");
    expect(formatDate("")).toBe("No date");
  });
});
