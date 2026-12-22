import { act, fireEvent, render, screen, waitFor, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { afterEach, beforeEach, expect, it, vi } from "vitest";
import UsageDashboard from "../features/billing/UsageDashboard";
import { createBillingMock, MOCK_PROJECT, MOCK_WORKSPACE } from "../features/billing/mockClient";
import { BillingApiError } from "../features/billing/api";

beforeEach(() => {
  vi.useFakeTimers({ toFake: ["Date"] });
  vi.setSystemTime(new Date("2026-11-03T00:30:00Z"));
});
afterEach(() => { vi.restoreAllMocks(); vi.useRealTimers(); });
const region = (name: string) => screen.getByRole("region", { name });
const ready = async () => { await screen.findByRole("button", { name: "Next page" }); };
const cell = (day: string) => document.querySelector<HTMLElement>('.ant-picker-dropdown:not(.ant-picker-dropdown-hidden) td[title="' + day + '"]')!;

it("shows five member sections and never calls administrator endpoints", async () => {
  const client = createBillingMock("MEMBER");
  const members = vi.spyOn(client, "members");
  const breakdown = vi.spyOn(client, "breakdown");
  render(<UsageDashboard client={client} />);
  await ready();
  for (const name of ["Workspace quota", "Next reset", "My usage"]) expect(within(region("Billing overview")).getByRole("article", { name })).toBeInTheDocument();
  expect(region("My activity")).toBeInTheDocument();
  expect(region("My requests")).toBeInTheDocument();
  expect(screen.queryByRole("region", { name: "Member usage" })).not.toBeInTheDocument();
  expect(screen.queryByRole("region", { name: "Default member limit" })).not.toBeInTheDocument();
  expect(screen.queryByRole("region", { name: "Workspace breakdown" })).not.toBeInTheDocument();
  expect(screen.queryByRole("button", { name: "Set limit for Alex Morgan" })).not.toBeInTheDocument();
  expect(members).not.toHaveBeenCalled(); expect(breakdown).not.toHaveBeenCalled();
});

it.each(["ADMIN", "OWNER"] as const)("%s sees all eight sections, including inactive members", async role => {
  render(<UsageDashboard client={createBillingMock(role)} />);
  await screen.findByText("Riley Patel");
  expect(region("Default member limit")).toBeInTheDocument();
  expect(region("Workspace breakdown")).toBeInTheDocument();
  const inactive = screen.getByText("Riley Patel").closest("tr")!;
  expect(within(inactive).getByText("0")).toBeInTheDocument();
  expect(within(inactive).getAllByText("100,000")).toHaveLength(2);
  if (role === "ADMIN") expect(screen.queryByRole("button", { name: "Set limit for Alex Morgan" })).not.toBeInTheDocument();
});

it("lets an owner set their own limit and keeps other owner rows read-only", async () => {
  const user = userEvent.setup();
  const client = createBillingMock("OWNER");
  const ownerId = await client.currentUserId();
  const people = await client.people(MOCK_WORKSPACE);
  const otherOwner = { id: "second-owner", userId: "99999999-9999-4999-8999-999999999999", displayName: "Taylor Quinn", role: "OWNER" };
  vi.spyOn(client, "people").mockResolvedValue([...people, otherOwner]);
  const save = vi.spyOn(client, "setCap");

  render(<UsageDashboard client={client} />);
  await user.click(await screen.findByRole("button", { name: "Set limit for Alex Morgan" }));
  expect(screen.getByText("Taylor Quinn")).toBeVisible();
  expect(screen.queryByRole("button", { name: "Set limit for Taylor Quinn" })).not.toBeInTheDocument();

  const dialog = screen.getByRole("dialog");
  await user.click(within(dialog).getByLabelText("Set a token limit"));
  const input = within(dialog).getByLabelText("Token limit");
  await user.clear(input);
  await user.type(input, "250000");
  await user.click(within(dialog).getByRole("button", { name: "Save limit" }));

  await screen.findByText("Limit updated. Changes apply to the current billing period.");
  expect(save).toHaveBeenCalledExactlyOnceWith(MOCK_WORKSPACE, ownerId, 250000);
  await waitFor(() => expect(screen.getByText("Alex Morgan").closest("tr")).toHaveTextContent("250,000"));
});

it("does not render any model prices or costs even when estimates exist", async () => {
  const client = createBillingMock();
  const base = client.summary;
  vi.spyOn(client, "summary").mockImplementation(async q => ({ ...await base(q), estimatedCost: 9123.45, currency: "USD" }));
  render(<UsageDashboard client={client} />);
  await ready();
  expect(screen.queryByText(/Total cost|Estimated cost|USD|9123|\$/i)).not.toBeInTheDocument();
});

it.each(["overdrawn", "no-cap", "empty"] as const)("handles %s without fabricating errors", async scenario => {
  render(<UsageDashboard client={createBillingMock("MEMBER", scenario)} />);
  await ready();
  if (scenario === "overdrawn") expect(screen.getByText("Your workspace is over quota")).toBeInTheDocument();
  if (scenario === "no-cap") expect(screen.getByText("No individual limit")).toBeInTheDocument();
  if (scenario === "empty") expect(screen.getByText("No requests in this date range.")).toBeInTheDocument();
  expect(screen.queryByRole("alert")).not.toBeInTheDocument();
});

it("uses workspace-local dates with an inclusive same-day custom range and Apply", async () => {
  const user = userEvent.setup();
  const client = createBillingMock();
  const series = vi.spyOn(client, "timeseries");
  render(<UsageDashboard client={client} />);
  await ready();
  await user.selectOptions(screen.getByLabelText("Date range"), "custom");
  const start = screen.getByLabelText("Start date", { selector: "input" });
  const end = screen.getByLabelText("End date", { selector: "input" });
  expect(start).toHaveAttribute("readonly"); expect(end).toHaveAttribute("readonly");
  expect(start).toHaveValue("28 Oct 2026"); expect(end).toHaveValue("03 Nov 2026");
  await user.click(end);
  expect(cell("2026-11-04")).toHaveClass("ant-picker-cell-disabled");
  await user.click(document.querySelector<HTMLElement>(".ant-picker-dropdown:not(.ant-picker-dropdown-hidden) .ant-picker-header-prev-btn")!);
  expect(cell("2026-10-27")).toHaveClass("ant-picker-cell-disabled");
  expect(cell("2026-10-28")).not.toHaveClass("ant-picker-cell-disabled");
  // Choose the start day as the end day in the active month, just as a user would.
  await user.click(cell("2026-10-28"));
  expect(series).toHaveBeenCalledTimes(1);
  await user.click(screen.getByRole("button", { name: "Apply" }));
  await waitFor(() => expect(series).toHaveBeenLastCalledWith(expect.objectContaining({
    start: "2026-10-28", end: "2026-10-28", workspaceId: MOCK_WORKSPACE, tz: "Australia/Sydney", scope: "me",
  })));
});

it("paginates personal requests and resets the page on project changes without filtering team breakdown", async () => {
  const user = userEvent.setup(); const client = createBillingMock();
  const requests = vi.spyOn(client, "requests"); const groups = vi.spyOn(client, "breakdown");
  render(<UsageDashboard client={client} />); await ready();
  await user.click(screen.getByRole("button", { name: "Next page" }));
  await waitFor(() => expect(requests).toHaveBeenLastCalledWith(expect.objectContaining({ scope: "me" }), 2, 5));
  await user.selectOptions(screen.getByLabelText("Project", { exact: true }), MOCK_PROJECT);
  await waitFor(() => expect(requests).toHaveBeenLastCalledWith(expect.objectContaining({ projectId: MOCK_PROJECT, scope: "me" }), 1, 5));
  expect(groups).toHaveBeenLastCalledWith(expect.objectContaining({ workspaceId: MOCK_WORKSPACE, tz: "Australia/Sydney", scope: "workspace" }), "agent");
  expect(groups.mock.calls.at(-1)?.[0]).not.toHaveProperty("projectId");
});

it("distinguishes system failures from unmetered usage and chargeable cancellation", async () => {
  render(<UsageDashboard client={createBillingMock()} />); await ready();
  expect(within(region("My requests")).getAllByText("Not charged").length).toBeGreaterThan(0);
  expect(within(region("My requests")).getAllByText("Includes unmetered usage").length).toBeGreaterThan(0);
  const cancelled = within(region("My requests").querySelector("tbody")!).getAllByText("Cancelled")[0].closest("tr")!;
  expect(within(cancelled).queryByText("Not charged")).not.toBeInTheDocument();
});

it("saves zero as a real limit and refreshes the member's effective allowance", async () => {
  const user = userEvent.setup(); const client = createBillingMock(); const save = vi.spyOn(client, "setCap");
  render(<UsageDashboard client={client} />);
  await user.click(await screen.findByRole("button", { name: "Set limit for Sam Chen" }));
  const dialog = screen.getByRole("dialog"); const input = within(dialog).getByLabelText("Token limit");
  await user.clear(input); await user.type(input, "0");
  await user.click(within(dialog).getByRole("button", { name: "Save limit" }));
  await waitFor(() => expect(save).toHaveBeenCalledWith(MOCK_WORKSPACE, "44444444-4444-4444-8444-444444444444", 0));
  await screen.findByText("Limit updated. Changes apply to the current billing period.");
  expect(within(screen.getByText("Sam Chen").closest("tr")!).getByText("0")).toBeInTheDocument();
});

it("clears an override to the workspace default and shows the combined-quota warning", async () => {
  const user = userEvent.setup(); const client = createBillingMock(); const save = vi.spyOn(client, "setCap");
  render(<UsageDashboard client={client} />);
  await user.click(await screen.findByRole("button", { name: "Set limit for Sam Chen" }));
  const dialog = screen.getByRole("dialog");
  const input = within(dialog).getByLabelText("Token limit");
  await user.clear(input); await user.type(input, "3000000");
  expect(within(dialog).getByText(/workspace quota remains the final limit/)).toBeInTheDocument();
  await user.click(within(dialog).getByLabelText("Use workspace default"));
  await user.click(within(dialog).getByRole("button", { name: "Save limit" }));
  await waitFor(() => expect(save).toHaveBeenCalledWith(MOCK_WORKSPACE, "44444444-4444-4444-8444-444444444444", null));
  await screen.findByText("Limit updated. Changes apply to the current billing period.");
  expect(within(screen.getByText("Sam Chen").closest("tr")!).getByText("Workspace default")).toBeInTheDocument();
});

it("updates the default without overwriting member overrides", async () => {
  const user = userEvent.setup(); const client = createBillingMock(); const save = vi.spyOn(client, "setDefault");
  render(<UsageDashboard client={client} />);
  await user.click(await screen.findByRole("button", { name: "Edit limit" }));
  const dialog = screen.getByRole("dialog"); const input = within(dialog).getByLabelText("Token limit");
  await user.clear(input); await user.type(input, "200000");
  await user.click(within(dialog).getByRole("button", { name: "Save limit" }));
  await waitFor(() => expect(save).toHaveBeenCalledWith(MOCK_WORKSPACE, 200000));
  await screen.findByText("Limit updated. Changes apply to the current billing period.");
  expect(within(screen.getByText("Sam Chen").closest("tr")!).getByText("150,000")).toBeInTheDocument();
});

it("shows retriable failures with a copyable trace instead of fake zero data", async () => {
  const user = userEvent.setup(); const client = createBillingMock();
  vi.spyOn(client, "overview").mockRejectedValueOnce(new BillingApiError("Billing unavailable", 50301, "test-trace-123", 503));
  const copy = vi.spyOn(navigator.clipboard, "writeText").mockResolvedValue();
  render(<UsageDashboard client={client} />);
  expect(await screen.findByRole("alert")).toHaveTextContent("Billing unavailable");
  expect(screen.queryByRole("region", { name: "Billing overview" })).not.toBeInTheDocument();
  await user.click(screen.getByRole("button", { name: "Copy trace ID" }));
  expect(copy).toHaveBeenCalledWith("test-trace-123");
  await user.click(screen.getByRole("button", { name: "Retry" }));
  await ready();
});

it("refreshes only overview every 30 visible seconds and cleans up after unmount", async () => {
  vi.useFakeTimers({ toFake: ["Date", "setInterval", "clearInterval"] });
  vi.setSystemTime(new Date("2026-11-03T00:30:00Z"));
  const visible = vi.spyOn(document, "visibilityState", "get").mockReturnValue("visible");
  const client = createBillingMock(); const overview = vi.spyOn(client, "overview"); const summary = vi.spyOn(client, "summary");
  const page = render(<UsageDashboard client={client} />); await ready();
  await act(async () => { await vi.advanceTimersByTimeAsync(30000); });
  expect(overview).toHaveBeenCalledTimes(2); expect(summary).toHaveBeenCalledTimes(1);
  visible.mockReturnValue("hidden");
  await act(async () => { await vi.advanceTimersByTimeAsync(60000); });
  expect(overview).toHaveBeenCalledTimes(2);
  visible.mockReturnValue("visible"); fireEvent(document, new Event("visibilitychange"));
  await waitFor(() => expect(overview).toHaveBeenCalledTimes(3));
  page.unmount(); await vi.advanceTimersByTimeAsync(30000);
  expect(overview).toHaveBeenCalledTimes(3);
});

it("ignores an old workspace response after switching workspace", async () => {
  const user = userEvent.setup(); const client = createBillingMock();
  vi.spyOn(client, "workspaces").mockResolvedValue([{ id: "old", name: "Old workspace" }, { id: "new", name: "New workspace" }]);
  const base = await client.overview("old");
  let resolve!: (value: typeof base) => void;
  vi.spyOn(client, "overview").mockImplementation(id => id === "old" ? new Promise(done => { resolve = done; }) : Promise.resolve({ ...base, workspace: { ...base.workspace, available: 765432 } }));
  render(<UsageDashboard client={client} />);
  // The picker renders disabled and empty until the workspace list loads; wait for the option itself.
  await screen.findByRole("option", { name: "New workspace" });
  await user.selectOptions(screen.getByRole("combobox", { name: "Workspace" }), "new");
  await screen.findByText("765,432");
  await act(async () => { resolve({ ...base, workspace: { ...base.workspace, available: 999999 } }); });
  expect(screen.queryByText("999,999")).not.toBeInTheDocument();
});

it("does not grant administrator presentation when the access check fails", async () => {
  const client = createBillingMock();
  vi.spyOn(client, "adminAccess").mockRejectedValue(new BillingApiError("Access check unavailable", 50301, "access-trace", 503));
  const members = vi.spyOn(client, "members");
  render(<UsageDashboard client={client} />); await ready();
  expect(screen.getByRole("alert")).toHaveTextContent("Access check unavailable");
  expect(members).not.toHaveBeenCalled();
});
