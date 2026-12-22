import { describe, expect, it } from "vitest";

import type { Issue, IssueState } from "../api/issueApi";
import type { Project } from "../api/projectApi";
import type { Workspace } from "../api/workspaceApi";
import { API_ORIGIN } from "../config/api";
import {
  avatarSrc,
  canUseAiFeatures,
  formatDueDate,
  initials,
  isOverdue,
  isUuidLike,
  priorityLabel,
  statusFromIssue,
  toTask,
} from "./MyTaskPage";

describe("canUseAiFeatures", () => {
  it("allows project admins and workspace owners/admins", () => {
    expect(canUseAiFeatures("PROJECT_ADMIN", "VIEWER")).toBe(true);
    expect(canUseAiFeatures(undefined, "OWNER")).toBe(true);
    expect(canUseAiFeatures(undefined, "ADMIN")).toBe(true);
  });

  it("rejects developers and plain members", () => {
    expect(canUseAiFeatures("DEVELOPER", "MEMBER")).toBe(false);
    expect(canUseAiFeatures(undefined, undefined)).toBe(false);
  });
});

describe("statusFromIssue", () => {
  it("maps state categories to display statuses", () => {
    const withCategory = (category: string) =>
      ({ state: { category } }) as Issue;

    expect(statusFromIssue(withCategory("STARTED"))).toBe("In Progress");
    expect(statusFromIssue(withCategory("COMPLETED"))).toBe("Done");
    expect(statusFromIssue(withCategory("CANCELLED"))).toBe("In Review");
    expect(statusFromIssue(withCategory("BACKLOG"))).toBe("To Do");
    expect(statusFromIssue({} as Issue)).toBe("To Do");
  });
});

describe("priorityLabel", () => {
  it("labels each supported priority", () => {
    expect(priorityLabel("LOW")).toBe("Low");
    expect(priorityLabel("MEDIUM")).toBe("Medium");
    expect(priorityLabel("HIGH")).toBe("High");
    expect(priorityLabel("URGENT")).toBe("Urgent");
  });

  it("passes through unknown values", () => {
    expect(priorityLabel("WEIRD" as never)).toBe("WEIRD");
  });
});

describe("initials", () => {
  it("builds a monogram from a name", () => {
    expect(initials("John Doe")).toBe("JD");
    expect(initials("alice.smith@example.com")).toBe("AS");
  });

  it("falls back to U for empty values", () => {
    expect(initials("")).toBe("U");
    expect(initials(undefined)).toBe("U");
  });
});

describe("isUuidLike", () => {
  it("detects uuid-shaped strings", () => {
    expect(
      isUuidLike("11111111-1111-1111-1111-111111111111")
    ).toBe(true);
  });

  it("rejects ordinary names and empty values", () => {
    expect(isUuidLike("Alice")).toBe(false);
    expect(isUuidLike(undefined)).toBe(false);
  });
});

describe("avatarSrc", () => {
  it("resolves relative paths against the API origin", () => {
    expect(avatarSrc("/avatars/1.png")).toBe(`${API_ORIGIN}/avatars/1.png`);
  });

  it("leaves absolute http(s) URLs untouched", () => {
    expect(avatarSrc("https://cdn.example/x.png")).toBe(
      "https://cdn.example/x.png"
    );
  });

  it("returns undefined when absent", () => {
    expect(avatarSrc(undefined)).toBeUndefined();
  });
});

describe("formatDueDate", () => {
  // Due dates now match the shared English calendar display.
  it("formats a date value as DD MMM YYYY in English", () => {
    expect(formatDueDate("2026-08-09")).toBe("09 Aug 2026");
  });

  it("returns 'No date' when absent", () => {
    expect(formatDueDate(undefined)).toBe("No date");
    expect(formatDueDate("")).toBe("No date");
  });
});

describe("isOverdue", () => {
  it("flags dates before today", () => {
    const yesterday = new Date(Date.now() - 24 * 60 * 60 * 1000)
      .toISOString()
      .slice(0, 10);
    expect(isOverdue(yesterday)).toBe(true);
  });

  it("does not flag today or absent dates", () => {
    const today = new Date().toISOString().slice(0, 10);
    expect(isOverdue(today)).toBe(false);
    expect(isOverdue(undefined)).toBe(false);
  });
});

describe("toTask", () => {
  const issue: Issue = {
    id: "i-1",
    projectId: "p-1",
    issueKey: "PRJ-7",
    title: "Ship the feature",
    state: { id: "st-1", name: "In Progress", category: "STARTED" },
    priority: "HIGH",
    assignees: [{ userId: "u-1", displayName: "Alice" }],
    labels: [{ id: "l-1", name: "frontend", color: "#6366f1" }],
    dueDate: "2026-08-15",
    commentCount: 3,
  };
  const project: Project = {
    id: "p-1",
    workspaceId: "w-1",
    name: "Cake",
    identifier: "PRJ",
    status: "ACTIVE",
    currentUserRole: "DEVELOPER",
  };
  const workspace: Workspace = {
    id: "w-1",
    name: "Workspace A",
    role: "MEMBER",
  };
  const states: IssueState[] = [
    {
      id: "st-1",
      projectId: "p-1",
      name: "In Progress",
      category: "STARTED",
      color: "#333",
      sortOrder: 1,
      isDefault: false,
    },
  ];

  it("maps an issue into the page's Task shape with project context", () => {
    const task = toTask(issue, project, workspace, states);

    expect(task).toMatchObject({
      id: "i-1",
      title: "Ship the feature",
      issueKey: "PRJ-7",
      tags: ["frontend"],
      status: "In Progress",
      priority: "HIGH",
      assignees: [{ userId: "u-1", displayName: "Alice" }],
      dueDate: "2026-08-15",
      comments: 3,
      projectId: "p-1",
      projectName: "Cake",
      projectRole: "DEVELOPER",
      workspaceName: "Workspace A",
      workspaceRole: "MEMBER",
    });
    expect(task.states).toBe(states);
  });
});
