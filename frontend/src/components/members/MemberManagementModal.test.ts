import { describe, expect, it } from "vitest";

import { displayName } from "./MemberManagementModal";

describe("displayName", () => {
  it("prefers the display name", () => {
    expect(
      displayName({
        id: "m-1",
        userId: "u-1",
        displayName: "Alice",
        email: "alice@example.com",
        role: "MEMBER",
      })
    ).toBe("Alice");
  });

  it("falls back to email when there is no display name", () => {
    expect(
      displayName({
        id: "m-2",
        userId: "u-2",
        email: "bob@example.com",
        role: "MEMBER",
      })
    ).toBe("bob@example.com");
  });

  it("falls back to the user id when neither name nor email exists", () => {
    expect(
      displayName({ id: "m-3", userId: "u-3", role: "MEMBER" })
    ).toBe("u-3");
  });
});
