import { act, render, screen, waitFor, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { afterEach, beforeEach, expect, it, vi } from "vitest";
import { getIssueDetail, getIssues } from "../../../api/issueApi";
import AiResult from "../components/AiResult";
import { initialRequestView, type RequestView } from "../state";
import type { Citation } from "../types";
import type { LoadedTask } from "./registry";
import RiskCards from "./RiskCards";

vi.mock("../../../api/issueApi", () => ({ getIssueDetail: vi.fn(), getIssues: vi.fn() }));

const taskId = "44444444-4444-4444-8444-444444444444";
const secondTaskId = "99999999-9999-4999-8999-999999999999";
const projectId = "11111111-1111-4111-8111-111111111111";
const otherProject = "22222222-2222-4222-8222-222222222222";
const card = { taskId, level: "HIGH", reasons: [{ rule: "DUE_SOON", detail: "Review the upcoming deadline." }],
  citationIds: ["source-1"] };
const output = { cards: [card] };
const citation: Citation = { id: "source-1", kind: "TASK", refId: taskId, title: "Task from evidence",
  link: `/projects/${projectId}/board?issue=${taskId}` };
const task: LoadedTask = { id: taskId, projectId, title: "Loaded task" };
const view: RequestView = { ...initialRequestView, status: "SUCCEEDED", agentOrder: ["risk-run"],
  agents: { "risk-run": { agentRunId: "risk-run", agentId: "risk", title: "Risk analysis",
    renderer: "risk_cards", status: "SUCCEEDED", output } } };

function detail(overrides: Partial<Awaited<ReturnType<typeof getIssueDetail>>> = {}) {
  return { ...task, title: "Fetched task", ...overrides } as Awaited<ReturnType<typeof getIssueDetail>>;
}
beforeEach(() => {
  // Unknown task IDs now resolve through a Promise-returning detail mock.
  vi.mocked(getIssueDetail).mockReset().mockResolvedValue(detail());
  vi.mocked(getIssues).mockReset();
});
// Resolution uses only the existing detail endpoint, never a project-wide list.
afterEach(() => {
  expect(getIssues).not.toHaveBeenCalled();
});

function expectTask(title: string, id = taskId) {
  const name = screen.getByText(title ? `Task: ${title}` : "Task", { selector: "strong" });
  expect(within(name.closest("li")!).getByText(`(${id})`)).toBeInTheDocument();
  return name;
}

it("passes loaded tasks through the result panel and registry and shows title plus ID", async () => {
  const user = userEvent.setup();
  render(<AiResult view={{ ...view, citations: [citation] }} pending={false} projectId={projectId} loadedTasks={[task]} />);
  await user.click(screen.getByText("Analysis results"));
  expect(expectTask("Loaded task")).toBeVisible();
  expect(screen.queryByText("Task: Task from evidence")).not.toBeInTheDocument();
  expect(screen.getByText("Review the upcoming deadline.")).toBeVisible();
  expect(screen.getByRole("link", { name: "Citation 1" })).toHaveAttribute("href", citation.link);
  expect(getIssueDetail).not.toHaveBeenCalled();
});

it("distinguishes tasks with identical titles by their visible IDs", () => {
  render(<RiskCards output={{ cards: [card, { ...card, taskId: secondTaskId }] }} projectId={projectId}
    loadedTasks={[task, { ...task, id: secondTaskId }]} />);
  const rows = screen.getAllByRole("listitem");
  expect(rows).toHaveLength(2);
  expect(within(rows[0]).getByText("Task: Loaded task")).toBeInTheDocument();
  expect(within(rows[0]).getByText(`(${taskId})`)).toBeInTheDocument();
  expect(within(rows[1]).getByText("Task: Loaded task")).toBeInTheDocument();
  expect(within(rows[1]).getByText(`(${secondTaskId})`)).toBeInTheDocument();
  expect(getIssueDetail).not.toHaveBeenCalled();
});

it("queries missing task details and reveals risks only after scope verification", async () => {
  render(<RiskCards output={output} projectId={projectId} />);
  expect(screen.getByRole("status")).toHaveTextContent("Checking task scope");
  expect(screen.queryByText("Review the upcoming deadline.")).not.toBeInTheDocument();
  await screen.findByText("Task: Fetched task");
  expectTask("Fetched task");
  expect(screen.getByText("High risk")).toBeInTheDocument();
  expect(screen.getByText("Review the upcoming deadline.")).toBeInTheDocument();
  expect(getIssueDetail).toHaveBeenCalledExactlyOnceWith(taskId);
  expect(screen.queryByRole("status")).not.toBeInTheDocument();
});

it("shows zero risks and no task rows for an empty cards array", () => {
  render(<RiskCards output={{ cards: [] }} projectId={projectId} loadedTasks={[task]} />);
  expect(screen.getByText("Risks found: 0")).toBeInTheDocument();
  expect(screen.queryAllByRole("listitem")).toHaveLength(0);
  expect(getIssueDetail).not.toHaveBeenCalled();
});

it("silently excludes a known foreign task without querying it", () => {
  render(<RiskCards output={output} projectId={projectId} loadedTasks={[{ ...task, projectId: otherProject }]} />);
  expect(screen.getByText("Risks found: 0")).toBeInTheDocument();
  expect(screen.queryAllByRole("listitem")).toHaveLength(0);
  expect(screen.queryByText("Review the upcoming deadline.")).not.toBeInTheDocument();
  expect(screen.queryByRole("note")).not.toBeInTheDocument();
  expect(getIssueDetail).not.toHaveBeenCalled();
});

it("does not match a loaded task by title or a different ID", async () => {
  render(<RiskCards output={output} projectId={projectId} loadedTasks={[{ ...task, id: secondTaskId }]} />);
  await screen.findByText("Task: Fetched task");
  expect(screen.queryByText("Task: Loaded task")).not.toBeInTheDocument();
  expect(getIssueDetail).toHaveBeenCalledExactlyOnceWith(taskId);
});

it("updates immediately when the caller supplies or renames an already-loaded task", () => {
  const { rerender } = render(<RiskCards output={output} projectId={projectId} />);
  rerender(<RiskCards output={output} projectId={projectId} loadedTasks={[task]} />);
  expectTask("Loaded task");
  rerender(<RiskCards output={output} projectId={projectId} loadedTasks={[{ ...task, title: "Renamed task" }]} />);
  expectTask("Renamed task");
  expect(screen.queryByText("Task: Loaded task")).not.toBeInTheDocument();
});

it("does not retain a previous project's title after switching scope", () => {
  const { rerender } = render(<RiskCards output={output} projectId={projectId} loadedTasks={[task]} />);
  rerender(<RiskCards output={output} projectId={otherProject} loadedTasks={[task]} />);
  expect(screen.queryAllByRole("listitem")).toHaveLength(0);
  expect(screen.queryByText("Task: Loaded task")).not.toBeInTheDocument();
  rerender(<RiskCards output={output} projectId={otherProject}
    loadedTasks={[{ ...task, projectId: otherProject, title: "Current project task" }]} />);
  expectTask("Current project task");
  expect(getIssueDetail).not.toHaveBeenCalled();
});

it("keeps the ID when a loaded title is blank", () => {
  render(<RiskCards output={output} projectId={projectId} loadedTasks={[{ ...task, title: "  " }]} />);
  expectTask("");
  expect(getIssueDetail).not.toHaveBeenCalled();
});

it("does not resolve task names from citations arriving during or after streaming", async () => {
  const user = userEvent.setup();
  const { rerender } = render(<AiResult view={{ ...view, status: "RUNNING" }} pending projectId={projectId} />);
  await user.click(screen.getByText("Analysis results"));
  await screen.findByText("Task: Fetched task");
  rerender(<AiResult view={{ ...view, citations: [citation] }} pending={false} projectId={projectId} />);
  expectTask("Fetched task");
  expect(screen.queryByText("Task: Task from evidence")).not.toBeInTheDocument();
  // Citations remain available as answer evidence, not as the task-name source.
  expect(screen.getByRole("link", { name: "Task from evidence" })).toBeInTheDocument();
  expect(screen.getByRole("link", { name: "Citation 1" })).toHaveAttribute("href", citation.link);
  expect(getIssueDetail).toHaveBeenCalledExactlyOnceWith(taskId);
});

it("silently excludes a foreign task returned by the detail endpoint", async () => {
  vi.mocked(getIssueDetail).mockResolvedValue(detail({ projectId: otherProject }));
  render(<RiskCards output={output} projectId={projectId} />);
  await screen.findByText("Risks found: 0");
  expect(screen.queryAllByRole("listitem")).toHaveLength(0);
  expect(screen.queryByText("Review the upcoming deadline.")).not.toBeInTheDocument();
});

it.each([{ id: secondTaskId }, { projectId: undefined }])("does not reveal a malformed detail response: %j", async (overrides) => {
  vi.mocked(getIssueDetail).mockResolvedValue(detail(overrides));
  render(<RiskCards output={output} projectId={projectId} />);
  expect(await screen.findByRole("alert")).toHaveTextContent("Unable to verify task scope");
  expect(screen.getByText("Verified risks: 0")).toBeInTheDocument();
  expect(screen.queryAllByRole("listitem")).toHaveLength(0);
  expect(screen.queryByText("Risks found: 0")).not.toBeInTheDocument();
});

it("shows unavailable scope on a failed lookup and caches the failure", async () => {
  vi.mocked(getIssueDetail).mockRejectedValue(new Error("Task unavailable"));
  const { rerender } = render(<RiskCards output={output} projectId={projectId} />);
  await screen.findByRole("alert");
  rerender(<RiskCards output={{ cards: [{ ...card }] }} projectId={projectId} />);
  await waitFor(() => expect(getIssueDetail).toHaveBeenCalledOnce());
  expect(screen.queryByText("Review the upcoming deadline.")).not.toBeInTheDocument();
});

it("deduplicates detail reads for repeated cards and rerenders", async () => {
  const { rerender } = render(<RiskCards output={{ cards: [card, { ...card }] }} projectId={projectId} />);
  await waitFor(() => expect(screen.getAllByText("Task: Fetched task")).toHaveLength(2));
  rerender(<RiskCards output={{ cards: [{ ...card }] }} projectId={projectId} />);
  expectTask("Fetched task");
  expect(getIssueDetail).toHaveBeenCalledExactlyOnceWith(taskId);
});

it("ignores a late lookup from the previous project", async () => {
  let finish!: (task: Awaited<ReturnType<typeof getIssueDetail>>) => void;
  vi.mocked(getIssueDetail).mockImplementationOnce(() => new Promise((resolve) => { finish = resolve; }))
    .mockResolvedValue(detail({ projectId: otherProject, title: "Current project task" }));
  const { rerender } = render(<RiskCards output={output} projectId={projectId} />);
  rerender(<RiskCards output={output} projectId={otherProject} />);
  await screen.findByText("Task: Current project task");
  await act(async () => { finish(detail({ title: "Old project task" })); });
  expectTask("Current project task");
  expect(screen.queryByText("Task: Old project task")).not.toBeInTheDocument();
});

it.each([{ projectId: "invalid-project", taskId }, { projectId, taskId: "invalid-task" }])(
  "skips detail reads for invalid scope identifiers: %j", (scope) => {
    render(<RiskCards output={{ cards: [{ ...card, taskId: scope.taskId }] }} projectId={scope.projectId} />);
    expect(screen.getByRole("alert")).toHaveTextContent("Unable to verify task scope");
    expect(getIssueDetail).not.toHaveBeenCalled();
  },
);
