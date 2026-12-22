import { render, screen, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { afterEach, beforeEach, expect, it, vi } from "vitest";
import UsageDashboard from "./UsageDashboard";
import { billingClient } from "./api";
import { parseRequests } from "./contracts";
import { billingFixture } from "../../test/billingFixtures";
import { respondWithBillingFixtures, sharedWorkspaceId, sharedJson } from "../../test/billingSharedHarness";

const fetchMock = vi.fn<typeof fetch>();
type RequestExample = { method: string; path: string; body?: { cap: number } };
const example = (category: string) => billingFixture(`${category}/request.json`) as RequestExample;

beforeEach(() => {
  // Match the shared November billing period; timers remain real for user interactions.
  vi.useFakeTimers({ toFake: ["Date"] }); vi.setSystemTime(new Date("2026-11-16T01:00:00Z"));
  fetchMock.mockReset(); vi.stubGlobal("fetch", fetchMock); localStorage.setItem("accessToken", "shared-test-token");
});
afterEach(() => { vi.unstubAllGlobals(); vi.restoreAllMocks(); vi.useRealTimers(); localStorage.removeItem("accessToken"); });

const requestCases = [
  { category: "billing_overview", response: "member.json", invoke: () => billingClient.overview(sharedWorkspaceId) },
  { category: "billing_members", response: "response.json", invoke: () => billingClient.members(sharedWorkspaceId) },
  { category: "billing_member_caps", response: "response.json", invoke: () => {
    const request = example("billing_member_caps");
    return billingClient.setCap(sharedWorkspaceId, request.path.split("/").at(-1)!, request.body!.cap);
  } },
  { category: "billing_default_cap", response: "response.json", invoke: () =>
    billingClient.setDefault(sharedWorkspaceId, example("billing_default_cap").body!.cap) },
];
// Add browser-specific checks against shared requests; response schema and scenarios are covered once elsewhere.
it.each(requestCases)("matches the unchanged $category request example at the gateway boundary", async ({ category, response, invoke }) => {
  const request = example(category), reply = billingFixture(`${category}/${response}`);
  fetchMock.mockResolvedValue(sharedJson(reply)); await expect(invoke()).resolves.toEqual(reply);
  const [url, options] = fetchMock.mock.calls[0];
  expect(new URL(String(url)).pathname).toBe(request.path);
  expect(options?.method).toBe(request.method);
  expect(options?.body ? JSON.parse(String(options.body)) : undefined).toEqual(request.body);
  const headers = new Headers(options?.headers);
  expect(headers.get("Authorization")).toBe("Bearer shared-test-token");
  for (const name of ["X-Auth-Source", "X-User-Id", "X-Username"]) expect(headers.has(name)).toBe(false);
  expect(headers.get("X-Request-Id")).toBeTruthy();
});

it("searches and filters unchanged shared history containing null metadata", async () => {
  const user = userEvent.setup(), items = parseRequests(billingFixture("usage_stats/requests.json")).items;
  respondWithBillingFixtures(fetchMock); render(<UsageDashboard />);
  await screen.findByRole("button", { name: "Next page" });
  const history = within(screen.getByRole("region", { name: "My requests" }));
  const body = () => screen.getByRole("region", { name: "My requests" }).querySelector("tbody")!;
  expect(body().querySelectorAll("tr")).toHaveLength(items.length);
  expect(history.getByRole("button", { name: "Preview unavailable" })).toBeInTheDocument();
  expect(history.getByText("Unavailable")).toBeInTheDocument();
  await user.type(history.getByRole("textbox", { name: "Search this page" }), items[1].messagePreview!);
  expect(body().querySelectorAll("tr")).toHaveLength(1);
  expect(history.getByRole("button", { name: items[1].messagePreview! })).toBeInTheDocument();
  await user.clear(history.getByRole("textbox", { name: "Search this page" }));
  await user.selectOptions(history.getByRole("combobox", { name: "Filter results on this page" }), "SUCCEEDED");
  expect(body().querySelectorAll("tr")).toHaveLength(1);
  expect(history.getByRole("button", { name: items[2].messagePreview! })).toBeInTheDocument();
  await user.selectOptions(history.getByRole("combobox", { name: "Filter results on this page" }), "");
  expect(body().querySelectorAll("tr")).toHaveLength(items.length);
  expect(screen.queryByRole("alert")).not.toBeInTheDocument();
});

it("opens nullable shared history details with neutral English placeholders and the original request ID", async () => {
  const user = userEvent.setup(), item = parseRequests(billingFixture("usage_stats/requests.json")).items[0];
  respondWithBillingFixtures(fetchMock); render(<UsageDashboard />);
  await user.click(await screen.findByRole("button", { name: "Preview unavailable" }));
  const dialog = within(await screen.findByRole("dialog"));
  expect(dialog.getByText("Preview unavailable")).toBeInTheDocument();
  expect(dialog.getByText("Unavailable / 0 measured tokens")).toBeInTheDocument();
  expect(dialog.getByText(`Request ID: ${item.requestId}`)).toBeInTheDocument();
  expect(dialog.queryByText("Not charged")).not.toBeInTheDocument();
});

it("isolates malformed shared history while keeping the balance and daily chart usable", async () => {
  respondWithBillingFixtures(fetchMock);
  const valid = fetchMock.getMockImplementation()!;
  fetchMock.mockImplementation(async (input, options) => {
    if (new URL(String(input)).pathname.endsWith("/ai/usage/requests")) {
      // Mutate a clone only for this negative case; the shared JSON is never rewritten.
      const invalid = parseRequests(billingFixture("usage_stats/requests.json")); invalid.items[0].tokens.output = -1;
      return sharedJson(invalid);
    }
    return valid(input, options);
  });
  render(<UsageDashboard />);
  expect(await screen.findByRole("alert")).toHaveTextContent("requests.items[0].tokens.output");
  expect(screen.getByText("shared-fixture-trace")).toBeInTheDocument();
  expect(screen.getByRole("region", { name: "Billing overview" })).toBeInTheDocument();
  expect(await screen.findByRole("figure", { name: "Daily requests chart" })).toBeInTheDocument();
  expect(screen.queryByText("No requests in this date range.")).not.toBeInTheDocument();
});
