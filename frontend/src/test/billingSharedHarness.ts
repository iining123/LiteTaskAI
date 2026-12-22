import type { Mock } from "vitest";
import { billingFixture } from "./billingFixtures";

export const sharedWorkspaceId = "11111111-1111-4111-8111-111111111111";
export const sharedMemberId = "22222222-2222-4222-8222-222222222222";
export const sharedOwnerId = "44444444-4444-4444-8444-444444444444";
export const sharedJson = (body: unknown, status = 200) => new Response(JSON.stringify(body), {
  status, headers: { "Content-Type": "application/json", "X-Trace-Id": "shared-fixture-trace" },
});
const corePage = (items: unknown[]) => sharedJson({ code: 0, data: { items, hasNext: false } });

/** Billing/P5 payloads are imported unchanged; only unrelated core catalogs need a local test stub. */
export function respondWithBillingFixtures(fetchMock: Mock<typeof fetch>, scenario = "member", admin = false, emptyHistory = false) {
  fetchMock.mockImplementation(async input => {
    const path = new URL(String(input)).pathname;
    if (path === "/api/v1/workspaces") return corePage([{ id: sharedWorkspaceId, name: "Shared workspace" }]);
    if (path.endsWith("/admin-access")) return admin ? sharedJson({ code: 0, data: null }) : sharedJson({ code: 40302, message: "Member only" }, 403);
    if (path.endsWith("/projects")) return corePage([]);
    if (path.includes("/billing/") && path.endsWith("/overview")) return sharedJson(billingFixture(`billing_overview/${scenario}.json`));
    if (path.includes("/billing/") && path.endsWith("/members")) return sharedJson(billingFixture("billing_members/response.json"));
    if (path.endsWith("/members")) return corePage([
      { id: "active", userId: sharedMemberId, displayName: "Sam Chen", role: "ADMIN" },
      { id: "inactive", userId: "33333333-3333-4333-8333-333333333333", displayName: "Riley Patel", role: "MEMBER" },
      { id: "owner", userId: sharedOwnerId, displayName: "Alex Morgan", role: "OWNER" },
    ]);
    if (path.includes("/ai/usage/")) {
      const endpoint = path.split("/").at(-1)!;
      return sharedJson(billingFixture(`usage_stats/${endpoint === "requests" && emptyHistory ? "requests_empty" : endpoint}.json`));
    }
    throw new Error(`Unexpected shared-fixture HTTP call: ${path}`);
  });
}
