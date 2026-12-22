import { beforeEach, describe, expect, it, vi } from "vitest";

import type { Issue } from "../api/issueApi";
import { getIssues } from "../api/issueApi";
import type { Project } from "../api/projectApi";
import { getProjects } from "../api/projectApi";
import type { Workspace } from "../api/workspaceApi";
import { getWorkspaces } from "../api/workspaceApi";
import { buildTaskAwarePrompt } from "./aiTaskContext";
import { formatLocalDate } from "./dateTime";

vi.mock("../api/workspaceApi", () => ({ getWorkspaces: vi.fn() }));
vi.mock("../api/projectApi", () => ({ getProjects: vi.fn() }));
vi.mock("../api/issueApi", () => ({ getIssues: vi.fn() }));

const DAY_MS = 24 * 60 * 60 * 1000;

function dateDaysFromNow(days: number) {
  return formatLocalDate(new Date(Date.now() + days * DAY_MS));
}

const workspace: Workspace = {
  id: "ws-1",
  name: "Workspace A",
};

const project: Project = {
  id: "proj-1",
  workspaceId: "ws-1",
  name: "Cake",
  identifier: "PRJ1",
  status: "ACTIVE",
};

function issue(overrides: Partial<Issue>): Issue {
  return {
    id: "issue-1",
    projectId: "proj-1",
    title: "Sample task",
    state: { id: "st-1", name: "To Do", category: "BACKLOG" },
    priority: "MEDIUM",
    assignees: [],
    ...overrides,
  };
}

beforeEach(() => {
  vi.clearAllMocks();
  vi.mocked(getWorkspaces).mockResolvedValue({ items: [workspace] });
  vi.mocked(getProjects).mockResolvedValue({ items: [project] });
  vi.mocked(getIssues).mockResolvedValue({ items: [] });
});

describe("buildTaskAwarePrompt", () => {
  it("embeds the user question and a dated snapshot header", async () => {
    const prompt = await buildTaskAwarePrompt("What should I do today?");

    expect(prompt).toContain("Current date:");
    expect(prompt).toContain("Upcoming-week boundary:");
    expect(prompt).toContain("User question: What should I do today?");
    expect(prompt).toContain("Live task snapshot:");
    expect(prompt).toContain("Snapshot includes all 1 accessible projects.");
  });

  it("sorts issues by risk: overdue, urgent, due-this-week, high, normal, completed", async () => {
    vi.mocked(getIssues).mockResolvedValue({
      items: [
        issue({
          id: "5",
          title: "Done task",
          state: { id: "st-done", name: "Done", category: "COMPLETED" },
          priority: "URGENT",
          dueDate: dateDaysFromNow(-1),
        }),
        issue({ id: "4", title: "Normal task", dueDate: dateDaysFromNow(10) }),
        issue({
          id: "3",
          title: "High task",
          priority: "HIGH",
          dueDate: dateDaysFromNow(10),
        }),
        issue({
          id: "2",
          title: "Urgent task",
          priority: "URGENT",
          dueDate: dateDaysFromNow(3),
        }),
        issue({
          id: "1",
          title: "Overdue task",
          priority: "LOW",
          dueDate: dateDaysFromNow(-1),
        }),
      ],
    });

    const prompt = await buildTaskAwarePrompt("priorities?");

    const positions = [
      "Overdue task",
      "Urgent task",
      "High task",
      "Normal task",
      "Done task",
    ].map((title) => prompt.indexOf(title));

    for (let i = 1; i < positions.length; i += 1) {
      expect(positions[i]).toBeGreaterThan(positions[i - 1]);
    }
  });

  it("formats each issue as a self-describing line", async () => {
    vi.mocked(getIssues).mockResolvedValue({
      items: [
        issue({
          issueKey: "PRJ1-42",
          title: "Fix the login bug",
          state: { id: "st-1", name: "In Progress", category: "STARTED" },
          priority: "HIGH",
          dueDate: dateDaysFromNow(2),
          assignees: [{ userId: "u1", displayName: "Alice" }],
          updatedAt: "2026-08-01T10:00:00",
        }),
      ],
    });

    const prompt = await buildTaskAwarePrompt("summarize");

    expect(prompt).toContain("- [Workspace A / PRJ1] PRJ1-42: Fix the login bug");
    expect(prompt).toContain("state=In Progress");
    expect(prompt).toContain("category=STARTED");
    expect(prompt).toContain("priority=HIGH");
    expect(prompt).toContain("assignees=Alice");
  });

  it("appends a note when there are no tasks", async () => {
    const prompt = await buildTaskAwarePrompt("anything?");

    expect(prompt).toContain("No tasks were returned by the accessible projects.");
  });

  it("reports truncation when more than 30 projects are accessible", async () => {
    const manyProjects: Project[] = Array.from({ length: 40 }, (_, index) => ({
      ...project,
      id: `proj-${index}`,
    }));
    vi.mocked(getProjects).mockResolvedValue({ items: manyProjects });

    const prompt = await buildTaskAwarePrompt("how many projects?");

    expect(prompt).toContain(
      "Snapshot includes 30 of 40 accessible projects."
    );
    expect(getIssues).toHaveBeenCalledTimes(30);
  });

  it("caps the assembled prompt at the length budget", async () => {
    const manyIssues: Issue[] = Array.from({ length: 120 }, (_, index) =>
      issue({
        id: `i-${index}`,
        title: `A deliberately long task title used to fill the snapshot budget ${index}`,
      })
    );
    vi.mocked(getIssues).mockResolvedValue({ items: manyIssues });

    const prompt = await buildTaskAwarePrompt("fill it up");

    expect(prompt.length).toBeLessThanOrEqual(4000);
    expect(prompt).toContain("User question: fill it up");
  });

  it("returns the original prompt unchanged when loading fails", async () => {
    vi.mocked(getWorkspaces).mockRejectedValue(new Error("network down"));

    await expect(buildTaskAwarePrompt("still usable?")).resolves.toBe(
      "still usable?"
    );
  });

  it("tolerates a single failing project lookup via allSettled", async () => {
    const failingProject: Project = { ...project, id: "proj-broken" };
    vi.mocked(getProjects).mockResolvedValue({ items: [failingProject] });
    vi.mocked(getIssues)
      .mockRejectedValueOnce(new Error("boom"))
      .mockResolvedValueOnce({ items: [] });

    const prompt = await buildTaskAwarePrompt("robust?");

    expect(prompt).toContain("User question: robust?");
    expect(prompt).toContain("Live task snapshot:");
  });
});
