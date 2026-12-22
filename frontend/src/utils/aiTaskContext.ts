import { getIssues, type Issue } from "../api/issueApi";
import { getProjects, type Project } from "../api/projectApi";
import { getWorkspaces, type Workspace } from "../api/workspaceApi";
import { formatLocalDate } from "./dateTime";

/**
 * Builds a self-contained prompt for the AI assistant that embeds a live
 * snapshot of the user's tasks. The snapshot lets the model answer questions
 * about real work without needing any tool access itself.
 */
const MAX_PROMPT_LENGTH = 4000;
const MAX_CONTEXT_PROJECTS = 30;

type ProjectIssues = {
  workspace: Workspace;
  project: Project;
  issues: Issue[];
};

/** Whether an issue is in a terminal "completed" state. */
function isCompleted(issue: Issue) {
  return issue.state?.category?.toUpperCase() === "COMPLETED";
}

/**
 * Ranks an issue by how much attention it deserves. Lower values sort first.
 * Completed issues are pushed to the bottom of the snapshot; overdue ones rise
 * to the top, followed by urgent work and anything due inside the week.
 */
function taskRiskRank(issue: Issue, today: string, weekEnd: string) {
  if (isCompleted(issue)) return 100;
  if (issue.dueDate && issue.dueDate < today) return 0;
  if (issue.priority === "URGENT") return 1;
  if (issue.dueDate && issue.dueDate <= weekEnd) return 2;
  if (issue.priority === "HIGH") return 3;
  return 4;
}

/** Formats a single issue as one self-describing line for the snapshot. */
function taskLine(workspace: Workspace, project: Project, issue: Issue) {
  const assignees = issue.assignees
    ?.map((assignee) => assignee.displayName || assignee.userId)
    .join(", ");
  return [
    `- [${workspace.name} / ${project.identifier || project.name}] ${
      issue.issueKey ? `${issue.issueKey}: ` : ""
    }${issue.title}`,
    `state=${issue.state?.name || "Unknown"}`,
    `category=${issue.state?.category || "Unknown"}`,
    `priority=${issue.priority || "MEDIUM"}`,
    `due=${issue.dueDate || "none"}`,
    `assignees=${assignees || "unassigned"}`,
    `updated=${issue.updatedAt || "unknown"}`,
  ].join(" | ");
}

/**
 * Fetches workspaces, projects, and issues for the current user. Individual
 * failures are tolerated (allSettled) so one broken workspace never blanks the
 * whole snapshot. Large trees are capped at {@link MAX_CONTEXT_PROJECTS}.
 */
async function loadProjectIssues() {
  const workspaceResult = await getWorkspaces();
  const workspaces = workspaceResult.items ?? [];
  const projectResults = await Promise.allSettled(
    workspaces.map(async (workspace) => ({
      workspace,
      projects: (await getProjects(workspace.id)).items ?? [],
    }))
  );

  const projectScopes = projectResults.flatMap((result) =>
    result.status === "fulfilled"
      ? result.value.projects.map((project) => ({
          workspace: result.value.workspace,
          project,
        }))
      : []
  );
  const selectedScopes = projectScopes.slice(0, MAX_CONTEXT_PROJECTS);
  const issueResults = await Promise.allSettled(
    selectedScopes.map(async ({ workspace, project }) => ({
      workspace,
      project,
      issues: (await getIssues(project.id)).items ?? [],
    }))
  );

  return {
    projects: issueResults.flatMap((result) =>
      result.status === "fulfilled" ? [result.value] : []
    ) as ProjectIssues[],
    totalProjects: projectScopes.length,
    truncatedProjects: projectScopes.length > selectedScopes.length,
  };
}

/**
 * Enriches a user prompt with a dated, risk-sorted task snapshot.
 *
 * If any part of loading or assembling the snapshot fails, the original prompt
 * is returned unchanged so the assistant stays usable. The header also always
 * fits within {@link MAX_PROMPT_LENGTH}; issue lines are appended until the
 * budget is exhausted.
 */
export async function buildTaskAwarePrompt(userPrompt: string) {
  try {
    const snapshot = await loadProjectIssues();
    const now = new Date();
    const today = formatLocalDate(now);
    const weekEndDate = new Date(now);
    weekEndDate.setDate(weekEndDate.getDate() + 7);
    const weekEnd = formatLocalDate(weekEndDate);
    const allIssues = snapshot.projects
      .flatMap(({ workspace, project, issues }) =>
        issues.map((issue) => ({ workspace, project, issue }))
      )
      .sort(
        (a, b) =>
          taskRiskRank(a.issue, today, weekEnd) -
          taskRiskRank(b.issue, today, weekEnd)
      );

    const header = [
      "Answer the user using the live LiteTask data snapshot below.",
      `Current date: ${today}. Upcoming-week boundary: ${weekEnd}.`,
      "Treat an incomplete task as overdue when due is before the current date.",
      "Treat overdue, URGENT/HIGH priority, or due within seven days as at risk.",
      "Do not ask the user to provide project-system access; this snapshot is that access.",
      snapshot.truncatedProjects
        ? `Snapshot includes ${snapshot.projects.length} of ${snapshot.totalProjects} accessible projects.`
        : `Snapshot includes all ${snapshot.totalProjects} accessible projects.`,
      "",
      `User question: ${userPrompt}`,
      "",
      "Live task snapshot:",
    ].join("\n");

    if (header.length >= MAX_PROMPT_LENGTH) return userPrompt;
    let contextualPrompt = header;
    for (const { workspace, project, issue } of allIssues) {
      const line = taskLine(workspace, project, issue);
      if (contextualPrompt.length + line.length + 1 > MAX_PROMPT_LENGTH) break;
      contextualPrompt += `\n${line}`;
    }

    if (allIssues.length === 0) {
      contextualPrompt += "\nNo tasks were returned by the accessible projects.";
    }
    return contextualPrompt;
  } catch {
    return userPrompt;
  }
}
