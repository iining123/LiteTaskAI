import { render, screen, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { beforeEach, expect, it, vi } from "vitest";
import TaskDetailModal, { taskSummaryStorageKey } from "./TaskDetailModal";
import { createRequest } from "../../features/agent-system/api";
import { getIssueDetail, updateIssue } from "../../api/issueApi";
import { createIssueComment, listIssueComments } from "../../api/commentApi";
import { getProjectDetail, listProjectMembers } from "../../api/projectApi";
import { getCurrentIdentity, getMyProfile } from "../../api/userApi";
import { listIssueLabels } from "../../api/issueLabelApi";

vi.mock("../../features/agent-system/api", async (original) => ({
  ...await original<typeof import("../../features/agent-system/api")>(), createRequest: vi.fn(),
}));
vi.mock("../../api/issueApi", async (original) => ({
  ...await original<typeof import("../../api/issueApi")>(), getIssueDetail: vi.fn(), updateIssue: vi.fn(),
}));
vi.mock("../../api/commentApi", async (original) => ({
  ...await original<typeof import("../../api/commentApi")>(), listIssueComments: vi.fn(), createIssueComment: vi.fn(),
}));
vi.mock("../../api/projectApi", async (original) => ({
  ...await original<typeof import("../../api/projectApi")>(), getProjectDetail: vi.fn(), listProjectMembers: vi.fn(),
}));
vi.mock("../../api/userApi", () => ({ getCurrentIdentity: vi.fn(), getMyProfile: vi.fn() }));
vi.mock("../../api/issueLabelApi", () => ({ listIssueLabels: vi.fn() }));

const detail = { id: "task-1", projectId: "project-1", title: "Task context marker",
  description: "Task description marker", priority: "HIGH" as const,
  state: { id: "state-1", name: "In Progress", category: "STARTED" }, labels: [], assignees: [], activities: [] };
const comment = { id: "comment-1", issueId: "task-1", author: { userId: "member-1", displayName: "Reviewer" }, content: "Discussion context marker" };
const page = <T,>(items: T[]) => ({ items, total: items.length, page: 1, size: 50, totalPages: 1, hasNext: false });
beforeEach(() => {
  vi.clearAllMocks();
  localStorage.clear();
  vi.stubGlobal("matchMedia", vi.fn(() => ({ matches: false, addListener: vi.fn(), removeListener: vi.fn(), addEventListener: vi.fn(), removeEventListener: vi.fn() })));
  vi.mocked(getIssueDetail).mockResolvedValue(detail);
  vi.mocked(updateIssue).mockResolvedValue(detail);
  vi.mocked(listIssueComments).mockResolvedValue(page([comment]));
  vi.mocked(createIssueComment).mockResolvedValue(comment);
  vi.mocked(getProjectDetail).mockResolvedValue({ id: "project-1", workspaceId: "workspace-1", name: "Project", identifier: "PRJ", status: "ACTIVE" });
  vi.mocked(listProjectMembers).mockResolvedValue(page([]));
  vi.mocked(getCurrentIdentity).mockResolvedValue({ userId: "user-1", displayName: "User", email: "user@example.invalid" });
  vi.mocked(getMyProfile).mockResolvedValue({ userId: "user-1", displayName: "User" });
  vi.mocked(listIssueLabels).mockResolvedValue([]);
  vi.mocked(createRequest).mockImplementation(async (_body, receive) => {
    const base = { requestId: "request-1", schemaVersion: 1 };
    receive({ seq: 1, event: { event: "answer", data: { ...base, delta: "Summary result" } } });
    receive({ seq: 2, event: { event: "done", data: { ...base, status: "SUCCEEDED",
      tokens: { inputCacheHit: 0, inputCacheMiss: 0, output: 0, reasoning: 0 } } } });
  });
});
it("uses the frozen Progress request fields with loaded context and caches the answer", async () => {
  const user = userEvent.setup();
  render(<TaskDetailModal issueId="task-1" open states={[]} canUseAi onClose={vi.fn()} />);
  await user.click(await screen.findByRole("button", { name: /Summarize Task/ }));
  await screen.findByText("Summary result");
  const body = vi.mocked(createRequest).mock.calls[0][0];
  expect(body).toMatchObject({ projectId: "project-1", taskId: "task-1", agentId: "progress" });
  expect(Object.keys(body).sort()).toEqual(["agentId", "clientRequestId", "message", "projectId", "taskId"]);
  expect(body.message).toContain(detail.title);
  expect(body.message).toContain(detail.description);
  expect(body.message).toContain(`Reviewer: ${comment.content}`);
  expect(body.message).toContain("Manager next steps");
  await waitFor(() => expect(localStorage.getItem(taskSummaryStorageKey("task-1"))).toBe("Summary result"));
});
it("bounds loaded comments to the message limit while preserving summary instructions", async () => {
  const user = userEvent.setup();
  const longDiscussion = "Discussion context marker ".repeat(400);
  vi.mocked(listIssueComments).mockResolvedValue(page([{ ...comment, content: longDiscussion }]));
  render(<TaskDetailModal issueId="task-1" open states={[]} canUseAi onClose={vi.fn()} />);
  await user.click(await screen.findByRole("button", { name: /Summarize Task/ }));
  await screen.findByText("Summary result");
  const body = vi.mocked(createRequest).mock.calls[0][0];
  expect(body.message.length).toBeLessThanOrEqual(4000);
  expect(body.message).toContain("Discussion context marker");
  expect(body.message).not.toContain(longDiscussion);
  expect(body.message).toContain("Manager next steps");
});

it("renders an existing cached task summary as Markdown without generating another request", async () => {
  // Reloading a cached summary must use the same formatting as a live answer.
  localStorage.setItem(taskSummaryStorageKey("task-1"), "## Cached summary\n\n**Progress:** In progress\n\n- Resolve blocker");
  render(<TaskDetailModal issueId="task-1" open states={[]} canUseAi onClose={vi.fn()} />);
  // Assert semantic output; JSDOM cannot reliably complete the existing modal's CSS animation.
  expect(await screen.findByRole("heading", { name: "Cached summary", level: 2 })).toBeInTheDocument();
  expect(screen.getByText("Progress:").tagName).toBe("STRONG");
  expect(screen.getByText("Resolve blocker").tagName).toBe("LI");
  expect(createRequest).not.toHaveBeenCalled();
  expect(localStorage.getItem(taskSummaryStorageKey("task-1"))).toContain("## Cached summary");
});

it("retains manual task editing and comment submission without invoking the AI API", async () => {
  const user = userEvent.setup();
  render(<TaskDetailModal issueId="task-1" open states={[]} canUseAi onClose={vi.fn()} />);
  await user.click(await screen.findByRole("button", { name: detail.title }));
  const title = screen.getByDisplayValue(detail.title);
  await user.clear(title);
  await user.type(title, "Edited task title");
  vi.mocked(getIssueDetail).mockResolvedValue({ ...detail, title: "Edited task title" });
  await user.click(screen.getByRole("button", { name: /^Save$/ }));
  expect(updateIssue).toHaveBeenCalledWith("task-1", { title: "Edited task title", description: detail.description });
  await screen.findByRole("button", { name: "Edited task title" });
  await user.type(screen.getByPlaceholderText("Write a comment… Type @ to mention someone"), "New comment");
  await user.keyboard("{Enter}");
  await waitFor(() => expect(createIssueComment).toHaveBeenCalledWith("task-1", { content: "New comment", mentionedUserIds: [] }));
  expect(createRequest).not.toHaveBeenCalled();
});
