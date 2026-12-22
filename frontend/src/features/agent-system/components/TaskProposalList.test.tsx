import { act, render, screen, waitFor, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { ConfigProvider } from "antd";
import { beforeEach, expect, it, vi } from "vitest";
import TaskProposalList from "./TaskProposalList";
import { confirmAction, rejectAction } from "../api";
import type { ActionProposal, ActionView } from "../types";

vi.mock("../api", async (original) => ({
  ...await original<typeof import("../api")>(), confirmAction: vi.fn(), rejectAction: vi.fn(),
}));
vi.mock("../../../api/projectApi", () => ({ listProjectMembers: vi.fn() }));

const proposals: ActionProposal[] = ["First task", "Second task", "Third task"].map((title, index) => ({
  actionId: `action-${index + 1}`, toolId: "create_task", summary: `Create ${title}`,
  args: { title }, editableFields: ["title"], expiresAt: "2099-01-01T00:00:00Z",
}));
const executed: ActionView = { actionId: "action-1", toolId: "create_task", summary: "Created",
  status: "EXECUTED", result: { id: "task-1" } };

// JSDOM cannot finish CSS transitions; keep review behavior independent of motion.
function renderSuggestions(onExecuted?: () => void) {
  return render(<ConfigProvider theme={{ token: { motion: false } }}>
    <TaskProposalList proposals={proposals} onExecuted={onExecuted} />
  </ConfigProvider>);
}

beforeEach(() => {
  vi.mocked(confirmAction).mockReset().mockResolvedValue(executed);
  vi.mocked(rejectAction).mockReset().mockResolvedValue({
    actionId: "action-2", toolId: "create_task", summary: "Rejected", status: "REJECTED",
  });
  vi.stubGlobal("matchMedia", vi.fn(() => ({ matches: false, addListener: vi.fn(), removeListener: vi.fn(),
    addEventListener: vi.fn(), removeEventListener: vi.fn() })));
});

it("renders three numbered suggestions without opening review controls", () => {
  renderSuggestions();
  const list = screen.getByRole("list", { name: "Task suggestions" });
  expect(within(list).getAllByRole("listitem")).toHaveLength(3);
  expect(screen.getByRole("button", { name: "Suggestion 3: Third task" })).toHaveTextContent("3");
  expect(screen.queryByRole("dialog")).not.toBeInTheDocument();
  expect(screen.queryByRole("button", { name: "Execute" })).not.toBeInTheDocument();
});

it("closing review preserves the draft and returns to the list without processing it", async () => {
  const user = userEvent.setup();
  renderSuggestions();
  await user.click(screen.getByRole("button", { name: "Suggestion 1: First task" }));
  const dialog = await screen.findByRole("dialog", { name: "Suggestion 1" });
  const title = within(dialog).getByRole("textbox", { name: "Task title" });
  await user.clear(title);
  await user.type(title, "Saved draft");
  await user.click(within(dialog).getByRole("button", { name: "Close" }));
  await waitFor(() => expect(screen.queryByRole("dialog")).not.toBeInTheDocument());
  expect(screen.getByRole("button", { name: "Suggestion 1: First task" })).toHaveTextContent("Pending");
  expect(confirmAction).not.toHaveBeenCalled();
  expect(rejectAction).not.toHaveBeenCalled();
  await user.click(screen.getByRole("button", { name: "Suggestion 1: First task" }));
  expect(await screen.findByRole("textbox", { name: "Task title" })).toHaveValue("Saved draft");
});

it("execution and rejection return to the list while other suggestions remain pending", async () => {
  const user = userEvent.setup();
  const refreshed = vi.fn();
  renderSuggestions(refreshed);
  await user.click(screen.getByRole("button", { name: "Suggestion 1: First task" }));
  const title = await screen.findByRole("textbox", { name: "Task title" });
  await user.clear(title);
  await user.type(title, "Reviewed task");
  await user.click(screen.getByRole("button", { name: "Execute" }));
  await waitFor(() => expect(screen.queryByRole("dialog")).not.toBeInTheDocument());
  expect(screen.getByRole("button", { name: "Suggestion 1: Reviewed task" })).toHaveTextContent("Executed");
  expect(confirmAction).toHaveBeenCalledExactlyOnceWith("action-1", { title: "Reviewed task" });
  expect(refreshed).toHaveBeenCalledOnce();
  await user.click(screen.getByRole("button", { name: "Suggestion 2: Second task" }));
  await user.click(await screen.findByRole("button", { name: "Reject" }));
  await waitFor(() => expect(screen.queryByRole("dialog")).not.toBeInTheDocument());
  expect(screen.getByRole("button", { name: "Suggestion 2: Second task" })).toHaveTextContent("Rejected");
  expect(screen.getByRole("button", { name: "Suggestion 3: Third task" })).toHaveTextContent("Pending");
  expect(rejectAction).toHaveBeenCalledExactlyOnceWith("action-2");
  expect(refreshed).toHaveBeenCalledOnce();
  // Opening a processed suggestion must never re-enable its write controls.
  await user.click(screen.getByRole("button", { name: "Suggestion 1: Reviewed task" }));
  const review = await screen.findByRole("dialog", { name: "Suggestion 1" });
  expect(within(review).queryByRole("button", { name: "Execute" })).not.toBeInTheDocument();
  expect(within(review).getByText("Executed", { exact: true })).toBeInTheDocument();
});

it("prevents closing the review or submitting again while execution is pending", async () => {
  let finish: ((action: ActionView) => void) | undefined;
  vi.mocked(confirmAction).mockImplementation(() => new Promise((resolve) => { finish = resolve; }));
  const user = userEvent.setup();
  renderSuggestions();
  await user.click(screen.getByRole("button", { name: "Suggestion 1: First task" }));
  await user.click(await screen.findByRole("button", { name: "Execute" }));
  const dialog = screen.getByRole("dialog", { name: "Suggestion 1" });
  expect(within(dialog).queryByRole("button", { name: "Close" })).not.toBeInTheDocument();
  expect(within(dialog).getByRole("button", { name: "Reject" })).toBeDisabled();
  await user.click(within(dialog).getByRole("button", { name: "Execute" }));
  expect(confirmAction).toHaveBeenCalledOnce();
  await act(async () => { finish?.(executed); });
  await waitFor(() => expect(screen.queryByRole("dialog")).not.toBeInTheDocument());
});

it("keeps failed confirmations visible with a readable error", async () => {
  vi.mocked(confirmAction).mockRejectedValue(new Error("Gateway unavailable"));
  const user = userEvent.setup();
  renderSuggestions();
  await user.click(screen.getByRole("button", { name: "Suggestion 1: First task" }));
  await user.click(await screen.findByRole("button", { name: "Execute" }));
  expect(await screen.findByRole("alert")).toHaveTextContent("Gateway unavailable");
  expect(screen.getByRole("dialog", { name: "Suggestion 1" })).toBeInTheDocument();
  await user.click(screen.getByRole("button", { name: "Close" }));
  await waitFor(() => expect(screen.queryByRole("dialog")).not.toBeInTheDocument());
});
