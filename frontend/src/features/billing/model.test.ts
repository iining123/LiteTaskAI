import { describe, expect, it, vi } from "vitest";
import { daysToReset, mergeMembers, requestLabels, validCap, validRange, zoned } from "./model";
import type { UsageRequest } from "./types";

describe("workspace time and section 4.4 display cases", () => {
  // Periods are returned by P1; P6 displays them and never derives the subscription schedule.
  it.each([
    ["2026-11-15T00:00:00+11:00", "Australia/Sydney", "15 Nov 2026 00:00"],
    ["2026-12-15T00:00:00+11:00", "Australia/Sydney", "15 Dec 2026 00:00"],
    ["2027-02-28T00:00:00+11:00", "Australia/Sydney", "28 Feb 2027 00:00"],
    ["2027-03-31T00:00:00+11:00", "Australia/Sydney", "31 Mar 2027 00:00"],
    ["2027-05-01T00:00:00+10:00", "Australia/Sydney", "1 May 2027 00:00"],
    ["2026-12-01T00:00:00+00:00", "UTC", "1 Dec 2026 00:00"],
    ["2027-01-01T00:00:00+11:00", "Australia/Sydney", "1 Jan 2027 00:00"],
    ["2028-03-29T00:00:00+11:00", "Australia/Sydney", "29 Mar 2028 00:00"],
  ])("formats backend reset %s in %s", (date, timezone, expected) => {
    expect(zoned(date, timezone, "D MMM YYYY HH:mm")).toBe(expected);
  });
  it("keeps Sydney dates when the computer uses an American timezone", () => {
    vi.stubEnv("TZ", "America/Los_Angeles");
    try { expect(zoned("2026-11-14T13:00:00Z", "Australia/Sydney")).toBe("15 Nov 2026"); }
    finally { vi.unstubAllEnvs(); }
  });
  it("counts local calendar days across a daylight-saving boundary", () => {
    vi.useFakeTimers(); vi.setSystemTime(new Date("2027-04-02T13:00:00Z"));
    try { expect(daysToReset("2027-04-05T00:00:00+10:00", "Australia/Sydney")).toBe(2); }
    finally { vi.useRealTimers(); }
  });
});
it("accepts inclusive same-day ranges but rejects reversed, future or impossible dates", () => {
  expect(validRange("2026-11-03", "2026-11-03", "2026-11-03")).toBe(true);
  for (const pair of [["2026-11-03", "2026-11-02"], ["2026-11-03", "2026-11-04"], ["2026-02-30", "2026-11-03"], ["", "2026-11-03"]])
    expect(validRange(pair[0], pair[1], "2026-11-03")).toBe(false);
});
it("accepts zero and rejects unsafe/non-integer token caps", () => {
  expect(validCap("0")).toBe(true); expect(validCap(" 100000 ")).toBe(true);
  for (const value of ["", "-1", "1.5", "1e6", "9007199254740992"]) expect(validCap(value)).toBe(false);
});
it("restores inactive members with default limits and sorts by actual usage", () => {
  const people = [{ id: "1", userId: "idle", role: "MEMBER" }, { id: "2", userId: "active", role: "OWNER" }];
  const usage = [{ userId: "active", used: 600, held: 0, cap: 1000, capSource: "MEMBER" as const, available: 400 }];
  const rows = mergeMembers(people, usage, 500);
  expect(rows.map(row => row.userId)).toEqual(["active", "idle"]);
  expect(rows[1].usage).toMatchObject({ used: 0, cap: 500, capSource: "DEFAULT", available: 500 });
  expect(mergeMembers(people, [], null)[0].usage).toMatchObject({ cap: null, available: null });
});
it("does not label cancellation as free or confuse charging with measurement", () => {
  expect(requestLabels({ terminationReason: "REQUEST_FAILED", metered: false } as UsageRequest)).toEqual(["Not charged", "Includes unmetered usage"]);
  expect(requestLabels({ terminationReason: "USER_CANCELLED", metered: true } as UsageRequest)).toEqual([]);
});
