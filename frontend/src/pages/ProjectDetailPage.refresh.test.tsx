import { render, screen, waitFor, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { ConfigProvider, message } from "antd";
import { MemoryRouter, Route, Routes } from "react-router-dom";
import { afterEach, beforeEach, expect, it, vi } from "vitest";
import ProjectDetailPage from "./ProjectDetailPage";
import Sidebar from "../components/layout/Sidebar";
import TaskProposalList from "../features/agent-system/components/TaskProposalList";
import { confirmAction, rejectAction } from "../features/agent-system/api";
import { getIssues, getIssueStates, listProjectIssues, type Issue } from "../api/issueApi";
import { getProjectDetail, listProjectMembers, listWorkspaceProjects } from "../api/projectApi";
import { listWorkspaces } from "../api/workspaceApi";
import { listIssueLabels } from "../api/issueLabelApi";
import { getCurrentIdentity, getMyProfile } from "../api/userApi";
import { getCurrentUser } from "../api/authApi";
import { getUnreadNotificationCount } from "../api/notificationApi";

vi.mock("../api/issueApi", async (original) => ({
  ...await original<typeof import("../api/issueApi")>(), getIssues: vi.fn(), getIssueStates: vi.fn(), listProjectIssues: vi.fn(),
}));
vi.mock("../api/projectApi", async (original) => ({
  ...await original<typeof import("../api/projectApi")>(), getProjectDetail: vi.fn(), listProjectMembers: vi.fn(), listWorkspaceProjects: vi.fn(),
}));
vi.mock("../api/workspaceApi", async (original) => ({
  ...await original<typeof import("../api/workspaceApi")>(), listWorkspaces: vi.fn(),
}));
vi.mock("../api/userApi", async (original) => ({
  ...await original<typeof import("../api/userApi")>(), getCurrentIdentity: vi.fn(), getMyProfile: vi.fn(),
}));
vi.mock("../api/authApi", async (original) => ({
  ...await original<typeof import("../api/authApi")>(), getCurrentUser: vi.fn(),
}));
vi.mock("../api/notificationApi", async (original) => ({
  ...await original<typeof import("../api/notificationApi")>(), getUnreadNotificationCount: vi.fn(),
}));
vi.mock("../api/issueLabelApi", () => ({ listIssueLabels: vi.fn() }));
vi.mock("../features/agent-system/api", async (original) => ({
  ...await original<typeof import("../features/agent-system/api")>(), confirmAction: vi.fn(), rejectAction: vi.fn(),
}));
vi.mock("../components/issues/TaskDetailModal", () => ({ default: () => null }));
vi.mock("../components/members/MemberManagementModal", () => ({ default: () => null }));
vi.mock("../components/issues/TaskBreakdownModal", () => ({
  // Inject a generated proposal; keep real review, confirmation and page refresh callbacks.
  default: ({ onExecuted, projectId }: { onExecuted?: () => void; projectId?: string }) =>
    <TaskProposalList proposals={[{ actionId: "action-1", toolId: "create_task", summary: "Create task",
      args: { title: "New AI task" }, editableFields: ["title"], expiresAt: "2099-01-01T00:00:00Z" }]}
      onExecuted={onExecuted} projectId={projectId} />,
}));

const project = { id: "project-1", workspaceId: "workspace-1", name: "Refresh project", identifier: "RP", status: "ACTIVE" };
const identity = { userId: "user-1", displayName: "Demo User", email: "demo@example.invalid" };
const page = <T,>(items: T[]) => ({ items, total: items.length, page: 1, size: 50, totalPages: 1, hasNext: false });
let tasks: Issue[];

beforeEach(() => {
  vi.clearAllMocks();
  tasks = Array.from({ length: 4 }, (_, i) => ({ id: `task-${i}`, projectId: project.id, title: `Task ${i}` }));
  vi.stubGlobal("matchMedia", vi.fn(() => ({ matches: false, addListener: vi.fn(), removeListener: vi.fn(),
    addEventListener: vi.fn(), removeEventListener: vi.fn() })));
  vi.stubGlobal("fetch", vi.fn().mockResolvedValue({ ok: true, json: async () => ({ code: 0, data: identity }) }));
  vi.mocked(getProjectDetail).mockResolvedValue(project);
  vi.mocked(listWorkspaceProjects).mockImplementation(async () => page([project]));
  vi.mocked(listWorkspaces).mockResolvedValue(page([{ id: "workspace-1", name: "Workspace", currentUserRole: "OWNER" }]));
  vi.mocked(listProjectMembers).mockResolvedValue(page([]));
  vi.mocked(listIssueLabels).mockResolvedValue([]);
  vi.mocked(getIssueStates).mockResolvedValue([]);
  vi.mocked(getIssues).mockReset().mockImplementation(async () => page([...tasks]));
  vi.mocked(listProjectIssues).mockImplementation(async () => page([...tasks]));
  vi.mocked(getCurrentIdentity).mockResolvedValue(identity);
  vi.mocked(getMyProfile).mockResolvedValue(identity);
  // The shared HTTP interceptor unwraps auth data despite the legacy Axios return type.
  vi.mocked(getCurrentUser).mockResolvedValue(identity as unknown as Awaited<ReturnType<typeof getCurrentUser>>);
  vi.mocked(getUnreadNotificationCount).mockResolvedValue({ count: 0 });
  vi.mocked(confirmAction).mockImplementation(async () => {
    tasks = [...tasks, { id: "new-task", projectId: project.id, title: "New AI task" }];
    return { actionId: "action-1", toolId: "create_task", summary: "Created task", status: "EXECUTED", result: { id: "new-task" } };
  });
  vi.mocked(rejectAction).mockResolvedValue({ actionId: "action-1", toolId: "create_task", summary: "Rejected", status: "REJECTED" });
});

afterEach(() => vi.unstubAllGlobals());

async function renderProject() {
  render(<ConfigProvider theme={{ token: { motion: false } }}><MemoryRouter initialEntries={["/projects/project-1/overview"]}>
    <Routes><Route path="/projects/:projectId/overview" element={<><Sidebar /><ProjectDetailPage tab="overview" /></>} /></Routes>
  </MemoryRouter></ConfigProvider>);
  await screen.findByText("Total Tasks");
  await waitFor(() => expect(sidebarProject()).toHaveTextContent(/4$/));
}

function sidebarProject() {
  return screen.getByRole("link", { name: "Refresh project" });
}

function overviewCount() {
  return screen.getByText("Total Tasks").closest("section")!;
}

it("refreshes the real Sidebar count and overview after executing an AI task without reload", async () => {
  const user = userEvent.setup();
  await renderProject();
  expect(within(overviewCount()).getByText("4")).toBeVisible();
  await user.click(screen.getByRole("button", { name: "Suggestion 1: New AI task" }));
  await user.click(await screen.findByRole("button", { name: "Execute" }));
  await waitFor(() => expect(within(overviewCount()).getByText("5")).toBeVisible());
  await waitFor(() => expect(sidebarProject()).toHaveTextContent(/5$/));
  expect(confirmAction).toHaveBeenCalledTimes(1);
});

it("does not change counts or refresh the Sidebar for a rejected proposal", async () => {
  const user = userEvent.setup();
  await renderProject();
  const reads = vi.mocked(listProjectIssues).mock.calls.length;
  await user.click(screen.getByRole("button", { name: "Suggestion 1: New AI task" }));
  await user.click(await screen.findByRole("button", { name: "Reject" }));
  await waitFor(() => expect(screen.getByRole("button", { name: "Suggestion 1: New AI task" })).toHaveTextContent("Rejected"));
  expect(sidebarProject()).toHaveTextContent(/4$/);
  expect(within(overviewCount()).getByText("4")).toBeVisible();
  expect(listProjectIssues).toHaveBeenCalledTimes(reads);
  expect(confirmAction).not.toHaveBeenCalled();
});

it("still updates the Sidebar when the independent overview refresh fails", async () => {
  const user = userEvent.setup();
  await renderProject();
  vi.mocked(getIssues).mockRejectedValueOnce(new Error("Task refresh unavailable"));
  const closed = Promise.resolve(true);
  const warning = vi.spyOn(message, "error").mockReturnValue(Object.assign(vi.fn(), { then: closed.then.bind(closed) }));
  try {
    await user.click(screen.getByRole("button", { name: "Suggestion 1: New AI task" }));
    await user.click(await screen.findByRole("button", { name: "Execute" }));
    await waitFor(() => expect(sidebarProject()).toHaveTextContent(/5$/));
    expect(warning).toHaveBeenCalledWith("The action was executed, but the task list could not be updated. Please refresh the page.");
    expect(confirmAction).toHaveBeenCalledTimes(1);
  } finally {
    warning.mockRestore();
  }
});
