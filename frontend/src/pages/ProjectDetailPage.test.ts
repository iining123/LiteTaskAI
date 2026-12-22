import { describe, expect, it } from "vitest";

import {
  canUseAiFeatures,
  categoryLabel,
  formatTimestampDate,
  labelBackground,
  normalizePriority,
} from "./ProjectDetailPage";

describe("canUseAiFeatures", () => {
  it("allows project admins and workspace owners/admins", () => {
    expect(canUseAiFeatures("PROJECT_ADMIN", "MEMBER")).toBe(true);
    expect(canUseAiFeatures(undefined, "OWNER")).toBe(true);
    expect(canUseAiFeatures(undefined, "ADMIN")).toBe(true);
  });

  it("rejects developers and plain members", () => {
    expect(canUseAiFeatures("DEVELOPER", "MEMBER")).toBe(false);
    expect(canUseAiFeatures(undefined, "VIEWER")).toBe(false);
  });
});

describe("categoryLabel", () => {
  it("maps state categories to display labels", () => {
    expect(categoryLabel("STARTED")).toBe("In Progress");
    expect(categoryLabel("COMPLETED")).toBe("Done");
    expect(categoryLabel("CANCELLED")).toBe("In Cancel");
    expect(categoryLabel("BACKLOG")).toBe("To Do");
    expect(categoryLabel(undefined)).toBe("To Do");
  });
});

describe("formatTimestampDate", () => {
  it("formats a UTC timestamp as a short date", () => {
    expect(formatTimestampDate("2026-03-05T10:00:00")).toBe("Mar 5");
  });

  it("returns 'No date' when absent", () => {
    expect(formatTimestampDate(undefined)).toBe("No date");
    expect(formatTimestampDate("")).toBe("No date");
  });
});

describe("normalizePriority", () => {
  it("passes through valid priorities", () => {
    expect(normalizePriority("LOW")).toBe("LOW");
    expect(normalizePriority("MEDIUM")).toBe("MEDIUM");
    expect(normalizePriority("HIGH")).toBe("HIGH");
    expect(normalizePriority("URGENT")).toBe("URGENT");
  });

  it("returns undefined for anything else", () => {
    expect(normalizePriority("low")).toBeUndefined();
    expect(normalizePriority("CRITICAL")).toBeUndefined();
    expect(normalizePriority(undefined)).toBeUndefined();
  });
});

describe("labelBackground", () => {
  it("appends an alpha tint to a 6-digit hex color", () => {
    expect(labelBackground("#aabbcc")).toBe("#aabbcc1f");
  });

  it("expands a 3-digit hex color before tinting", () => {
    expect(labelBackground("#abc")).toBe("#aabbcc1f");
  });

  it("falls back to a default tint for missing or invalid colors", () => {
    expect(labelBackground(undefined)).toBe("#ede9fe");
    expect(labelBackground("red")).toBe("#ede9fe");
  });
});
