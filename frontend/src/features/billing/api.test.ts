import { afterEach, beforeEach, expect, it, vi } from "vitest";
import { billingClient, billingHttp } from "./api";
import type { UsageQuery } from "./types";
import { billingFixture } from "../../test/billingFixtures";

const fetchMock = vi.fn<typeof fetch>();
const query: UsageQuery = { start: "2026-11-01", end: "2026-11-03", workspaceId: "workspace-id", tz: "Australia/Sydney", scope: "me" };
beforeEach(() => { fetchMock.mockReset(); vi.stubGlobal("fetch", fetchMock); localStorage.setItem("accessToken", "test-token"); });
afterEach(() => { vi.unstubAllGlobals(); localStorage.clear(); });
const json = (value: unknown, status = 200) => new Response(JSON.stringify(value), { status, headers: { "Content-Type": "application/json" } });
it.each(["summary", "timeseries"] as const)("sends required workspace/timezone/scope parameters for %s", async endpoint => {
  fetchMock.mockResolvedValue(json(billingFixture(`usage_stats/${endpoint}.json`)));
  await billingClient[endpoint]({ ...query, projectId: "project-id" });
  const [url, options] = fetchMock.mock.calls[0]; const params = new URL(String(url)).searchParams;
  expect(params.get("workspace_id")).toBe(query.workspaceId); expect(params.get("tz")).toBe(query.tz);
  expect(params.get("scope")).toBe("me"); expect(params.get("project_id")).toBe("project-id");
  expect(new Headers(options?.headers).get("Authorization")).toBe("Bearer test-token");
  expect(new Headers(options?.headers).has("X-Auth-Source")).toBe(false);
});
it("sends team scope/grouping while forcing requests to personal scope with pagination", async () => {
  fetchMock.mockResolvedValueOnce(json(billingFixture("usage_stats/breakdown.json")))
    .mockResolvedValueOnce(json(billingFixture("usage_stats/requests.json")));
  await billingClient.breakdown({ ...query, scope: "workspace" }, "model");
  let params = new URL(String(fetchMock.mock.calls[0][0])).searchParams;
  expect(params.get("scope")).toBe("workspace"); expect(params.get("group_by")).toBe("model");
  await billingClient.requests({ ...query, scope: "workspace" }, 2, 20);
  params = new URL(String(fetchMock.mock.calls[1][0])).searchParams;
  expect(params.get("scope")).toBe("me"); expect(params.get("page")).toBe("2"); expect(params.get("size")).toBe("20");
});
it("PUTs zero and null unchanged to individual/default cap endpoints", async () => {
  // Exercise extra zero/clear boundaries using clones of the shared shape, without editing producer JSON.
  const cap = billingFixture("billing_member_caps/response.json") as Record<string, unknown>;
  fetchMock.mockResolvedValueOnce(json({ ...cap, cap: 0 }))
    .mockResolvedValueOnce(json({ ...cap, cap: null, capSource: "DEFAULT" }))
    .mockResolvedValueOnce(json({ cap: null }));
  await billingClient.setCap("w", "u", 0); await billingClient.setCap("w", "u", null); await billingClient.setDefault("w", null);
  expect(fetchMock.mock.calls.map(call => JSON.parse(String(call[1]?.body)))).toEqual([{ cap: 0 }, { cap: null }, { cap: null }]);
  expect(String(fetchMock.mock.calls[2][0])).toContain("/billing/workspaces/w/member-caps/default");
  expect(fetchMock.mock.calls.every(call => call[1]?.method === "PUT")).toBe(true);
});
it("unwraps Java core envelopes and reads all pages of members", async () => {
  fetchMock.mockResolvedValueOnce(json({ code: 0, data: { items: [{ userId: "a" }], hasNext: true } }))
    .mockResolvedValueOnce(json({ code: 0, data: { items: [{ userId: "b" }], hasNext: false } }));
  expect(await billingClient.people("w")).toEqual([{ userId: "a" }, { userId: "b" }]);
  expect(String(fetchMock.mock.calls[1][0])).toContain("page=2");
});
it("treats 403 admin-access as member access, while propagating outages with trace", async () => {
  fetchMock.mockResolvedValueOnce(json({ code: 40302, message: "Member only" }, 403));
  expect(await billingClient.adminAccess("w")).toBe(false);
  fetchMock.mockResolvedValueOnce(json({ code: 50301, message: "Unavailable", traceId: "trace-001" }, 503));
  await expect(billingClient.adminAccess("w")).rejects.toMatchObject({ code: 50301, traceId: "trace-001", status: 503 });
});
it("does not turn invalid successful JSON into empty balances", async () => {
  fetchMock.mockResolvedValue(new Response("not json"));
  await expect(billingHttp("/billing/workspaces/w/overview")).rejects.toThrow("invalid response");
});
it("rejects malformed successful responses at the real HTTP boundary and preserves the response trace", async () => {
  const value = billingFixture("billing_overview/member.json") as Record<string, unknown>;
  value.workspace = { limit: "2000000", used: 0, held: 0, available: 2000000 };
  fetchMock.mockResolvedValue(new Response(JSON.stringify(value), { headers: { "X-Trace-Id": "contract-trace-123" } }));
  await expect(billingClient.overview("w")).rejects.toMatchObject({ traceId: "contract-trace-123", message: expect.stringContaining("overview.workspace.limit") });
});
it("does not accept an unexpected success envelope for direct P1/P5 responses", async () => {
  fetchMock.mockResolvedValue(json({ code: 0, data: billingFixture("usage_stats/summary.json") }));
  await expect(billingClient.summary(query)).rejects.toThrow("unexpected field");
});
