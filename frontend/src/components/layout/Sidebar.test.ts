import { describe, expect, it } from "vitest";

import { API_BASE_URL, API_ORIGIN } from "../../config/api";
import {
  initials,
  projectIdentifierFromName,
  resolveAvatarUrl,
} from "./Sidebar";

describe("projectIdentifierFromName", () => {
  it("builds an identifier from the words of a name", () => {
    expect(projectIdentifierFromName("Team Alpha")).toMatch(/^TA\d{2}$/);
  });

  it("falls back to PRJ for empty names", () => {
    expect(projectIdentifierFromName("")).toMatch(/^PRJ\d{2}$/);
    expect(projectIdentifierFromName(undefined)).toMatch(/^PRJ\d{2}$/);
  });
});

describe("resolveAvatarUrl", () => {
  it("passes through blob, data, and http(s) URLs", () => {
    expect(resolveAvatarUrl("blob:file-1")).toBe("blob:file-1");
    expect(resolveAvatarUrl("data:image/png;base64,AAAA")).toBe(
      "data:image/png;base64,AAAA"
    );
    expect(resolveAvatarUrl("https://cdn.example/x.png")).toBe(
      "https://cdn.example/x.png"
    );
  });

  it("resolves /api/ paths against the API origin", () => {
    expect(resolveAvatarUrl("/api/v1/files/1/download")).toBe(
      `${API_ORIGIN}/api/v1/files/1/download`
    );
  });

  it("resolves other absolute paths against the API base", () => {
    expect(resolveAvatarUrl("/avatars/1.png")).toBe(
      `${API_BASE_URL}/avatars/1.png`
    );
  });

  it("returns an empty string for missing or placeholder values", () => {
    expect(resolveAvatarUrl(undefined)).toBe("");
    expect(resolveAvatarUrl("string")).toBe("");
  });
});

describe("initials", () => {
  it("builds a monogram from a name", () => {
    expect(initials("John Doe")).toBe("JD");
    expect(initials("alice@example.com")).toBe("AE");
  });

  it("falls back to U for empty values", () => {
    expect(initials("")).toBe("U");
  });
});
