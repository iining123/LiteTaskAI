import { describe, expect, it } from "vitest";
import { billingFixture, billingFixturePaths, billingSamplePaths } from "../../test/billingFixtures";
import { ContractValidationError, parseOverview, parseMembers, parseMemberCap, parseDefaultCap, parseSummary, parseTimeseries, parseBreakdown, parseRequests } from "./contracts";
import { createBillingMock, type MockRole, type MockScenario } from "./mockClient";
import { recentRange } from "./model";

type Parser = (value: unknown) => unknown;
type KeyPath = (string | number)[];
const fixtureParser = (path: string): Parser => {
  if (path.startsWith("billing_overview/")) return parseOverview;
  if (path.startsWith("billing_members/")) return parseMembers;
  if (path.startsWith("billing_member_caps/")) return parseMemberCap;
  if (path.startsWith("billing_default_cap/")) return parseDefaultCap;
  if (path.includes("summary")) return parseSummary;
  if (path.includes("timeseries")) return parseTimeseries;
  if (path.includes("breakdown")) return parseBreakdown;
  if (path.includes("requests")) return parseRequests;
  throw new Error(`No receiver schema for shared sample ${path}`);
};
const at = (value: unknown, path: KeyPath): Record<string | number, unknown> => path.reduce<unknown>((item, key) => (item as Record<string | number, unknown>)[key], value) as Record<string | number, unknown>;
function objectPaths(value: unknown, path: KeyPath = []): KeyPath[] {
  if (Array.isArray(value)) return value.flatMap((item, index) => objectPaths(item, [...path, index]));
  if (value && typeof value === "object") return [path, ...Object.entries(value).flatMap(([key, item]) => objectPaths(item, [...path, key]))];
  return [];
}

it("requires all documented scenario files instead of silently skipping absent shared samples", () => {
  // Keep producer filenames and scenarios; supplementary boundaries are derived in memory, not new JSON.
  const expected = [
    ...["member", "admin", "overdrawn", "unlimited", "empty"].map(file => `billing_overview/${file}.json`),
    ...["summary", "timeseries", "breakdown", "requests", "requests_empty"].map(file => `usage_stats/${file}.json`),
    ...["billing_members", "billing_member_caps", "billing_default_cap"].map(folder => `${folder}/response.json`),
  ];
  expect(billingFixturePaths).toEqual(expected.sort());
  expect(billingSamplePaths).toEqual([...expected,
    ...["billing_overview", "billing_members", "billing_member_caps", "billing_default_cap"].map(folder => `${folder}/request.json`),
  ].sort());
  expect(() => billingFixture("missing.json")).toThrow("Missing shared billing fixture");
});

describe.each(billingFixturePaths)("strict receiver: %s", path => {
  const parse = fixtureParser(path);
  it("accepts the shared sample without coercing or changing it", () => {
    const value = billingFixture(path); expect(parse(value)).toBe(value);
  });
  it("rejects extra fields at every nested object", () => {
    for (const location of objectPaths(billingFixture(path))) {
      const value = billingFixture(path); at(value, location).unexpectedContractField = true;
      expect(() => parse(value), `${path}: ${location.join(".")}`).toThrow(ContractValidationError);
    }
  });
  it("rejects each missing required field and incorrect field type", () => {
    const original = billingFixture(path);
    for (const location of objectPaths(original)) for (const key of Object.keys(at(original, location))) {
      const missing = billingFixture(path); delete at(missing, location)[key];
      expect(() => parse(missing), `${path}: missing ${[...location, key].join(".")}`).toThrow(ContractValidationError);
      const wrong = billingFixture(path), item = at(wrong, location)[key];
      at(wrong, location)[key] = item === null ? {} : typeof item === "number" ? "123" : typeof item === "string" ? 123 : typeof item === "boolean" ? "false" : Array.isArray(item) ? {} : [];
      expect(() => parse(wrong), `${path}: invalid type ${[...location, key].join(".")}`).toThrow(ContractValidationError);
    }
  });
});

const invalidCases: [string, KeyPath, unknown][] = [
  ["billing_overview/member.json", ["unit"], "dollar"],
  ["billing_overview/member.json", ["period", "timezone"], "Mars/Base"],
  ["billing_overview/member.json", ["period", "timezone"], "+11:00"],
  ["billing_overview/member.json", ["period", "key"], "2026-02-30"],
  ["billing_overview/member.json", ["period", "start"], "2026-10-15T00:00:00"],
  ["billing_overview/member.json", ["me", "capSource"], "OWNER"],
  ["billing_overview/member.json", ["me", "used"], -1],
  ["billing_overview/member.json", ["workspace", "limit"], Number.MAX_SAFE_INTEGER + 1],
  ["billing_overview/member.json", ["workspace", "available"], 42],
  ["usage_stats/summary.json", ["requests"], 1.5],
  ["usage_stats/summary.json", ["tokens", "output"], -1],
  ["usage_stats/summary.json", ["estimatedCost"], NaN],
  ["usage_stats/breakdown.json", ["groupBy"], "user"],
  ["usage_stats/timeseries.json", ["points", 0, "day"], "2026-02-29"],
  ["usage_stats/requests.json", ["page"], 0],
  ["usage_stats/requests.json", ["size"], 101],
  ["usage_stats/requests.json", ["total"], 0],
  ["usage_stats/requests.json", ["items", 0, "requestId"], "not-a-uuid"],
  ["usage_stats/requests.json", ["items", 0, "status"], "SUCCESS"],
  ["usage_stats/requests.json", ["items", 0, "terminationReason"], "FUTURE_REASON"],
  ["usage_stats/requests.json", ["items", 2, "terminationReason"], "USER_CANCELLED"],
  ["usage_stats/requests.json", ["items", 0, "messagePreview"], "a".repeat(81)],
  ["usage_stats/requests.json", ["items", 0, "startedAt"], "2026-02-30T01:00:00Z"],
];
it.each(invalidCases)("rejects invalid values in %s at %s", (file, path, value) => {
  const sample = billingFixture(file); at(sample, path.slice(0, -1))[path.at(-1)!] = value;
  expect(() => fixtureParser(file)(sample)).toThrow(ContractValidationError);
});
it("accepts overdrawn balances, nullable caps/costs, and zero limits", () => {
  expect(parseOverview(billingFixture("billing_overview/overdrawn.json")).workspace.available).toBeLessThan(0);
  expect(parseOverview(billingFixture("billing_overview/unlimited.json")).me.cap).toBeNull();
  expect(parseSummary(billingFixture("usage_stats/summary.json")).estimatedCost).toBeNull();
  expect(parseDefaultCap({ cap: 0 })).toEqual({ cap: 0 });
});
it("does not expose private question text in schema error messages", () => {
  const value = parseRequests(billingFixture("usage_stats/requests.json"));
  value.items[0].messagePreview = "private question should not appear in diagnostics";
  value.items[0].tokens.output = -1;
  expect(() => parseRequests(value)).toThrow("requests.items[0].tokens.output");
  try { parseRequests(value); } catch (error) { expect(String(error)).not.toContain("private question"); }
});
it("preserves the team's nullable history metadata without inventing a terminal state", () => {
  const raw = billingFixture("usage_stats/requests.json");
  const value = parseRequests(raw);
  expect(value).toBe(raw);
  expect(value.items[0]).toMatchObject({ messagePreview: null, status: null, terminationReason: null });
});
it.each(["SUCCEEDED", "PARTIAL", "FAILED", "CANCELLED"] as const)("accepts the documented %s request status", status => {
  const value = parseRequests(billingFixture("usage_stats/requests.json"));
  value.items[0].status = status;
  value.items[0].terminationReason = status === "FAILED" ? "STALE_REQUEST" : status === "CANCELLED" ? "USER_CANCELLED" : "ANSWER_SAVED";
  expect(parseRequests(value).items[0].status).toBe(status);
});
it.each(["agent", "model", "tool", "project"] as const)("accepts the documented %s grouping", groupBy => {
  const value = parseBreakdown(billingFixture("usage_stats/breakdown.json")); value.groupBy = groupBy;
  expect(parseBreakdown(value).groupBy).toBe(groupBy);
});
it("preserves finite estimates without inventing pricing policy or converting zero to null", () => {
  const value = parseSummary(billingFixture("usage_stats/summary.json")); value.estimatedCost = 0;
  expect(parseSummary(value).estimatedCost).toBe(0);
  value.estimatedCost = -0.5;
  expect(parseSummary(value).estimatedCost).toBe(-0.5);
});
const previewCases = (["MEMBER", "ADMIN", "OWNER"] as MockRole[]).flatMap(role => (["normal", "overdrawn", "no-cap", "empty"] as MockScenario[]).map(scenario => ({ role, scenario })));
it.each(previewCases)("keeps the existing $role / $scenario preview client compatible with strict contracts", async ({ role, scenario }) => {
  const client = createBillingMock(role, scenario);
  const overview = parseOverview(await client.overview("w"));
  const query = { ...recentRange(7, overview.period.timezone), workspaceId: "w", tz: overview.period.timezone, scope: "me" as const };
  parseSummary(await client.summary(query)); parseTimeseries(await client.timeseries(query)); parseRequests(await client.requests(query, 1, 5));
  if (role !== "MEMBER") { parseMembers(await client.members("w")); parseBreakdown(await client.breakdown({ ...query, scope: "workspace" }, "agent")); }
});
