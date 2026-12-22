import { render, screen, within } from "@testing-library/react";
import { afterEach, beforeEach, expect, it, vi } from "vitest";
import UsageDashboard from "./UsageDashboard";
import { billingClient } from "./api";
import { billingFixture } from "../../test/billingFixtures";
import { respondWithBillingFixtures, sharedWorkspaceId as MOCK_WORKSPACE, sharedJson as json } from "../../test/billingSharedHarness";
import { parseOverview, parseRequests } from "./contracts";

const fetchMock = vi.fn<typeof fetch>();
beforeEach(() => {
  vi.useFakeTimers({ toFake: ["Date"] }); vi.setSystemTime(new Date("2026-11-16T01:00:00Z"));
  fetchMock.mockReset(); vi.stubGlobal("fetch", fetchMock);
});
afterEach(() => { vi.unstubAllGlobals(); vi.restoreAllMocks(); vi.useRealTimers(); });

function respondWithFixtures(overview: string, admin: boolean, empty = false) {
  respondWithBillingFixtures(fetchMock, overview, admin, empty);
}

it.each([
  { sample: "member", admin: false }, { sample: "admin", admin: true },
  { sample: "overdrawn", admin: false }, { sample: "unlimited", admin: false }, { sample: "empty", admin: false },
])("renders shared overview $sample through the real HTTP client and validator", async ({ sample, admin }) => {
  respondWithFixtures(sample, admin, sample === "empty");
  render(<UsageDashboard />);
  await screen.findByRole("button", { name: "Next page" });
  expect(screen.getByRole("region", { name: "Billing overview" })).toBeInTheDocument();
  expect(screen.queryByRole("alert")).not.toBeInTheDocument();
  expect(screen.queryByText(/Total cost|Estimated cost|USD|CNY/)).not.toBeInTheDocument();
  const overview = parseOverview(billingFixture(`billing_overview/${sample}.json`));
  const reset = screen.getByRole("article", { name: "Next reset" });
  // Read the backend's reset directly, using an independent Intl formatting oracle.
  expect(within(reset).getByText(new Intl.DateTimeFormat("en-AU", { timeZone: overview.period.timezone, day: "numeric", month: "short", year: "numeric" }).format(new Date(overview.period.nextResetAt)))).toBeInTheDocument();
  if (admin) {
    await screen.findByText("Riley Patel");
    const inactive = screen.getByText("Riley Patel").closest("tr")!;
    expect(within(inactive).getByText("0")).toBeInTheDocument();
    expect(screen.getByRole("region", { name: "Workspace breakdown" })).toBeInTheDocument();
    expect(screen.queryByRole("button", { name: "Set limit for Alex Morgan" })).not.toBeInTheDocument();
    const breakdown = fetchMock.mock.calls.map(([url]) => new URL(String(url))).find(url => url.pathname.endsWith("/breakdown"))!;
    expect(breakdown.searchParams.get("start")).toBe(overview.period.key);
    expect(breakdown.searchParams.get("tz")).toBe(overview.period.timezone);
  } else expect(screen.queryByRole("region", { name: "Member usage" })).not.toBeInTheDocument();
  if (sample === "overdrawn") expect(screen.getByText("Your workspace is over quota")).toBeInTheDocument();
  if (sample === "unlimited") expect(screen.getByText("No individual limit")).toBeInTheDocument();
  if (sample === "empty") expect(screen.getByText("No requests in this date range.")).toBeInTheDocument();
});
it("renders P5 shared rows in workspace time and distinguishes charging from metering", async () => {
  respondWithFixtures("member", false); render(<UsageDashboard />);
  await screen.findByRole("button", { name: "Next page" });
  const rows = screen.getByRole("region", { name: "My requests" }).querySelector("tbody")!;
  // Use an independent Intl oracle and sample-derived values, so legitimate timestamp changes remain valid.
  const timezone = parseOverview(billingFixture("billing_overview/member.json")).period.timezone;
  const items = parseRequests(billingFixture("usage_stats/requests.json")).items;
  const displayed = rows.querySelectorAll("tr"); expect(displayed).toHaveLength(items.length);
  items.forEach((item, index) => {
    const row = within(displayed[index]), date = new Date(item.startedAt);
    expect(row.getByRole("button", { name: item.messagePreview ?? "Preview unavailable" })).toBeInTheDocument();
    expect(row.getByText(new Intl.DateTimeFormat("en-AU", { timeZone: timezone, day: "numeric", month: "short" }).format(date))).toBeInTheDocument();
    expect(row.getByText(new Intl.DateTimeFormat("en-AU", { timeZone: timezone, hour: "2-digit", minute: "2-digit", hour12: false }).format(date))).toBeInTheDocument();
    expect(Boolean(row.queryByText("Includes unmetered usage"))).toBe(!item.metered);
    expect(Boolean(row.queryByText("Not charged"))).toBe(item.terminationReason !== null && ["REQUEST_FAILED", "STALE_REQUEST", "ADMISSION_FAILED"].includes(item.terminationReason));
    if (item.status === null) expect(row.getByText("Unavailable")).toBeInTheDocument();
  });
});
it("shows schema drift as a retriable error instead of rendering a fake zero balance", async () => {
  respondWithFixtures("member", false);
  const valid = fetchMock.getMockImplementation()!;
  fetchMock.mockImplementation(async (input, options) => {
    if (String(input).includes("/billing/") && String(input).endsWith("/overview")) {
      const invalid = billingFixture("billing_overview/member.json") as Record<string, unknown>;
      invalid.unexpected = true; return new Response(JSON.stringify(invalid), { headers: { "X-Trace-Id": "fixture-schema-trace" } });
    }
    return valid(input, options);
  });
  render(<UsageDashboard />);
  expect(await screen.findByRole("alert")).toHaveTextContent("unexpected field");
  expect(screen.getByText("fixture-schema-trace")).toBeInTheDocument();
  expect(screen.queryByRole("region", { name: "Billing overview" })).not.toBeInTheDocument();
});

const endpointCases = [
  { sample: "billing_overview/admin.json", invoke: () => billingClient.overview(MOCK_WORKSPACE) },
  { sample: "billing_members/response.json", invoke: () => billingClient.members(MOCK_WORKSPACE) },
  { sample: "billing_member_caps/response.json", invoke: () => billingClient.setCap(MOCK_WORKSPACE, "33333333-3333-4333-8333-333333333333", 200000) },
  { sample: "billing_default_cap/response.json", invoke: () => billingClient.setDefault(MOCK_WORKSPACE, 100000) },
  { sample: "usage_stats/requests_empty.json", invoke: () => billingClient.requests({ start: "2026-10-01", end: "2026-10-02", workspaceId: MOCK_WORKSPACE, scope: "me", tz: "Australia/Sydney" }, 1, 20) },
  ...["summary", "timeseries", "breakdown", "requests"].map(endpoint => ({ sample: `usage_stats/${endpoint}.json`, invoke: () => {
    const query = { start: "2026-11-14", end: "2026-11-16", workspaceId: MOCK_WORKSPACE, scope: "me" as const, tz: "Australia/Sydney" };
    if (endpoint === "summary") return billingClient.summary(query);
    if (endpoint === "timeseries") return billingClient.timeseries(query);
    if (endpoint === "breakdown") return billingClient.breakdown({ ...query, scope: "workspace" }, "agent");
    return billingClient.requests(query, 1, 5);
  } })),
];
it.each(endpointCases)("validates the shared response at $sample on its live API boundary", async ({ sample, invoke }) => {
  fetchMock.mockResolvedValue(json(billingFixture(sample)));
  await expect(invoke()).resolves.toEqual(billingFixture(sample));
});
it.each(endpointCases)("rejects schema drift at $sample on its live API boundary", async ({ sample, invoke }) => {
  fetchMock.mockResolvedValue(json({ ...billingFixture(sample) as Record<string, unknown>, extraField: true }));
  await expect(invoke()).rejects.toThrow("unexpected field");
});
