import { expect, it } from "vitest";
import { createBillingFixtureCatalog } from "./billingFixtureCatalog";
import { billingFixture, billingSamplePaths } from "./billingFixtures";
import { parseDefaultCap, parseMemberCap } from "../features/billing/contracts";

const sharedInputs = () => Object.fromEntries(billingSamplePaths.map(path => [path, billingFixture(path)]));

it("keeps legacy default-cap files out of member-cap receiver tests when old and shared samples coexist", () => {
  // Reproduce the CI directory mix without creating, changing or deleting any backend JSON files.
  const catalog = createBillingFixtureCatalog({ ...sharedInputs(),
    "billing_member_caps/default_set.json": { cap: 100000 },
    "billing_member_caps/default_clear.json": { cap: null },
    "billing_member_caps/member_set.json": { userId: "33333333-3333-4333-8333-333333333333", cap: 200000, capSource: "MEMBER" },
    "billing_members/normal.json": { periodKey: "2026-10-15", items: [] },
    "billing_overview/no_cap.json": {},
    "usage_stats/empty_requests.json": {},
  });
  expect(catalog.paths).toEqual(billingSamplePaths);
  expect(catalog.paths).toHaveLength(17);
  expect(catalog.responsePaths).toHaveLength(13);
  expect(() => catalog.read("billing_member_caps/default_set.json")).toThrow("Missing shared billing fixture");
  expect(() => catalog.read("billing_member_caps/default_clear.json")).toThrow("Missing shared billing fixture");
  expect(parseDefaultCap(catalog.read("billing_default_cap/response.json"))).toEqual(billingFixture("billing_default_cap/response.json"));
  expect(parseMemberCap(catalog.read("billing_member_caps/response.json"))).toEqual(billingFixture("billing_member_caps/response.json"));
});

it("fails on a missing required shared sample even when a similar legacy sample is present", () => {
  const inputs = sharedInputs();
  inputs["billing_member_caps/member_set.json"] = inputs["billing_member_caps/response.json"];
  delete inputs["billing_member_caps/response.json"];
  expect(() => createBillingFixtureCatalog(inputs)).toThrow("Missing shared billing fixture: backend/contracts/fixtures/billing_member_caps/response.json");
});
