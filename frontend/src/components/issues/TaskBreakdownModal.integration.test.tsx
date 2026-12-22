import { act, render, screen, waitFor, within } from "@testing-library/react";
import type { ComponentProps } from "react";
import { ConfigProvider } from "antd";
import userEvent from "@testing-library/user-event";
import { beforeEach, describe, expect, it, vi } from "vitest";
import { AiRequestError, confirmAction, createRequest, rejectAction } from "../../features/agent-system/api";
import { getIssueDetail } from "../../api/issueApi";
import TaskBreakdownModal from "./TaskBreakdownModal";
vi.mock("../../features/agent-system/api", async (original) => ({
  ...await original<typeof import("../../features/agent-system/api")>(),
  createRequest: vi.fn(), confirmAction: vi.fn(), rejectAction: vi.fn(),
}));
vi.mock("../../api/issueApi", () => ({ getIssueDetail: vi.fn() }));
vi.mock("../../api/projectApi", () => ({ listProjectMembers: vi.fn().mockResolvedValue({ items: [] }) }));
const base = { requestId: "request-1", schemaVersion: 1 };
const usage = { inputCacheHit: 0, inputCacheMiss: 0, output: 0, reasoning: 0 };
const proposal = { actionId: "action-1", toolId: "create_task", summary: "Create task: Build form",
  args: { title: "Build form", priority: "HIGH" }, editableFields: ["title"],
  expiresAt: "2099-01-01T00:00:00Z" };
// Exercise real dialogs without waiting for CSS transitions in JSDOM.
function mountBreakdown(props: ComponentProps<typeof TaskBreakdownModal>) {
  return render(<TaskBreakdownModal {...props} />, {
    wrapper: ({ children }) => <ConfigProvider theme={{ token: { motion: false } }}>{children}</ConfigProvider>,
  });
}
// Ant Design uses the same title ID for nested modals in test mode only.
function queryDialog(title: string) {
  return screen.queryAllByRole("dialog").find((dialog) => within(dialog).queryByText(title, { exact: true }));
}
async function findDialog(title: string) {
  return waitFor(() => {
    const dialog = queryDialog(title);
    expect(dialog).toBeDefined();
    return dialog!;
  });
}
async function openSuggestion(user: ReturnType<typeof userEvent.setup>) {
  await user.click(await screen.findByRole("button", { name: "Suggestion 1: Build form" }));
  return findDialog("Suggestion 1");
}
describe("TaskBreakdownModal multi-Agent integration", () => {
  beforeEach(() => {
    vi.mocked(getIssueDetail).mockResolvedValue({ id: "issue-1", projectId: "project-1" } as Awaited<ReturnType<typeof getIssueDetail>>);
    vi.mocked(confirmAction).mockReset();
    vi.mocked(rejectAction).mockReset();
    vi.mocked(createRequest).mockReset();
    vi.mocked(createRequest).mockImplementation(async (_body, receive) => {
      receive({ seq: 1, event: { event: "agent.started", data: { ...base, agentRunId: "run-1", agentId: "planning", title: "Task planning", renderer: "generic" } } });
      receive({ seq: 2, event: { event: "answer", data: { ...base, delta: "Planning complete" } } });
      receive({ seq: 3, event: { event: "action_proposal", data: { ...base, ...proposal } } });
      receive({ seq: 4, event: { event: "done", data: { ...base, status: "SUCCEEDED", tokens: usage } } });
    });
  });
  it("uses planning with task/project context and confirms edited proposals once", async () => {
    const user = userEvent.setup();
    const executed = vi.fn();
    let resolve: ((value: Awaited<ReturnType<typeof confirmAction>>) => void) | undefined;
    vi.mocked(confirmAction).mockImplementation(() => new Promise((done) => { resolve = done; }));
    mountBreakdown({ issueId: "issue-1", onClose: vi.fn(), onExecuted: executed, open: true });
    await waitFor(() => expect(screen.getByRole("button", { name: /Generate Breakdown/ })).toBeEnabled());
    await user.type(screen.getByRole("textbox", { name: "Hint optional" }), "Focus on validation");
    await user.click(screen.getByRole("button", { name: /Generate Breakdown/ }));
    expect(vi.mocked(createRequest).mock.calls[0][0]).toMatchObject({ projectId: "project-1", taskId: "issue-1", agentId: "planning" });
    const review = await openSuggestion(user);
    const title = within(review).getByRole("textbox", { name: "Task title" });
    await user.clear(title);
    await user.type(title, "Updated title");
    await user.click(screen.getByRole("button", { name: /^Execute$/ }));
    expect(screen.getByRole("button", { name: /^Reject$/ })).toBeDisabled();
    expect(confirmAction).toHaveBeenCalledExactlyOnceWith("action-1", { title: "Updated title" });
    await act(async () => { resolve?.({ actionId: "action-1", toolId: "create_task", summary: proposal.summary, status: "EXECUTED", result: { id: "created-task" } }); });
    await waitFor(() => expect(queryDialog("Suggestion 1")).toBeUndefined());
    expect(screen.getByRole("button", { name: "Suggestion 1: Updated title" })).toHaveTextContent("Executed");
    expect(executed).toHaveBeenCalledOnce();
    expect(screen.queryByRole("button", { name: /^Execute$/ })).not.toBeInTheDocument();
  });
  it("rejects a proposal without creating a task, even if the edited title is empty", async () => {
    const user = userEvent.setup();
    vi.mocked(rejectAction).mockResolvedValue({ actionId: "action-1", toolId: "create_task", summary: proposal.summary, status: "REJECTED" });
    mountBreakdown({ issueId: "issue-1", projectId: "project-1", onClose: vi.fn(), open: true });
    await user.click(screen.getByRole("button", { name: /Generate Breakdown/ }));
    const review = await openSuggestion(user);
    await user.clear(within(review).getByRole("textbox", { name: "Task title" }));
    await user.click(screen.getByRole("button", { name: /^Reject$/ }));
    await waitFor(() => expect(queryDialog("Suggestion 1")).toBeUndefined());
    expect(screen.getByRole("button", { name: "Suggestion 1: Build form" })).toHaveTextContent("Rejected");
    expect(confirmAction).not.toHaveBeenCalled();
    expect(rejectAction).toHaveBeenCalledExactlyOnceWith("action-1");
  });
  it("clears the result when the selected issue changes", async () => {
    const user = userEvent.setup();
    const { rerender } = mountBreakdown({ issueId: "issue-1", projectId: "project-1", onClose: vi.fn(), open: true });
    await user.click(screen.getByRole("button", { name: /Generate Breakdown/ }));
    expect(await screen.findByText("Planning complete")).toBeInTheDocument();
    rerender(<TaskBreakdownModal issueId="issue-2" projectId="project-1" onClose={vi.fn()} open />);
    await waitFor(() => expect(screen.queryByText("Planning complete")).not.toBeInTheDocument());
  });
  it("disables a proposal after the backend reports it already processed", async () => {
    const user = userEvent.setup();
    vi.mocked(confirmAction).mockRejectedValue(new AiRequestError("Already processed", 40905));
    mountBreakdown({ issueId: "issue-1", projectId: "project-1", onClose: vi.fn(), open: true });
    await user.click(screen.getByRole("button", { name: /Generate Breakdown/ }));
    await openSuggestion(user);
    await user.click(await screen.findByRole("button", { name: "Execute" }));
    expect(await screen.findByText("This action has already been processed.")).toBeInTheDocument();
    expect(screen.queryByRole("button", { name: "Execute" })).not.toBeInTheDocument();
    expect(confirmAction).toHaveBeenCalledOnce();
  });
  it("warns before discarding pending suggestions and can return to review", async () => {
    const user = userEvent.setup();
    const close = vi.fn();
    mountBreakdown({ issueId: "issue-1", projectId: "project-1", onClose: close, open: true });
    await user.click(screen.getByRole("button", { name: /Generate Breakdown/ }));
    await screen.findByRole("button", { name: "Suggestion 1: Build form" });
    const modal = screen.getByRole("dialog", { name: /AI Task Breakdown/ });
    await user.click(within(modal).getByRole("button", { name: "Close" }));
    const warning = await findDialog("Unreviewed task suggestions");
    expect(warning).toHaveTextContent("1 task suggestion still needs an Execute or Reject decision.");
    await user.click(within(warning).getByRole("button", { name: "Keep reviewing" }));
    await waitFor(() => expect(queryDialog("Unreviewed task suggestions")).toBeUndefined());
    expect(close).not.toHaveBeenCalled();
    expect(screen.getByRole("button", { name: "Suggestion 1: Build form" })).toHaveTextContent("Pending");
    await user.click(within(modal).getByRole("button", { name: "Close" }));
    await user.click(await screen.findByRole("button", { name: "Close anyway" }));
    expect(close).toHaveBeenCalledOnce();
    expect(confirmAction).not.toHaveBeenCalled();
    expect(rejectAction).not.toHaveBeenCalled();
  });
  it("closes without a pending-action warning after a rejection", async () => {
    const user = userEvent.setup();
    const close = vi.fn();
    vi.mocked(rejectAction).mockResolvedValue({ actionId: "action-1", toolId: "create_task", summary: proposal.summary, status: "REJECTED" });
    mountBreakdown({ issueId: "issue-1", projectId: "project-1", onClose: close, open: true });
    await user.click(screen.getByRole("button", { name: /Generate Breakdown/ }));
    await openSuggestion(user);
    await user.click(screen.getByRole("button", { name: "Reject" }));
    await waitFor(() => expect(queryDialog("Suggestion 1")).toBeUndefined());
    await user.click(within(screen.getByRole("dialog", { name: /AI Task Breakdown/ })).getByRole("button", { name: "Close" }));
    expect(close).toHaveBeenCalledOnce();
    expect(queryDialog("Unreviewed task suggestions")).toBeUndefined();
  });
});
