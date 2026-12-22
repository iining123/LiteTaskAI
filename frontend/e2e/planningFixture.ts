import type { IssueDetail } from "../src/api/issueApi";
import type { ActionProposal, ActionView } from "../src/features/agent-system/types";

type PreviewResponse = { status: number; body: ActionView | { code: number; message: string } };

/** Only the preview interprets the UI's instruction; no count field is added to the API. */
export function planningPreviewCount(message: string) {
  const count = Number(message.match(/\bat most (\d+) (?:tasks|actionable sub-tasks)\b/i)?.[1] ?? 1);
  return Math.min(20, Math.max(1, count));
}

/** In-memory task/action state for the mock preview, never a real backend write. */
export function createPlanningFixture(initialTasks: IssueDetail[], member: { userId: string; displayName: string }) {
  const tasks = [...initialTasks];
  const proposals = new Map<string, { projectId: string; proposal: ActionProposal }>();
  const processed = new Set<string>();
  const titles = ["Clarify project requirements", "Implement core changes", "Add regression tests",
    "Review API integration", "Prepare demo acceptance", "Document delivery notes"];

  function propose(projectId: string, message: string) {
    const requirement = message.split("\n").slice(1).join("\n").trim();
    return Array.from({ length: planningPreviewCount(message) }, (_, index) => {
      const title = titles[index] ?? `Task draft ${index + 1}`;
      const proposal: ActionProposal = {
        actionId: crypto.randomUUID(), toolId: "create_task", summary: `Create task: ${title}`,
        args: { title, description: requirement ? `Draft ${index + 1}: ${requirement}` : "Prepare the project delivery.",
          priority: index === 0 ? "HIGH" : "MEDIUM", assigneeIds: [] },
        editableFields: ["title", "description", "priority", "assigneeIds", "dueDate"],
        expiresAt: new Date(Date.now() + 3600000).toISOString(),
      };
      proposals.set(proposal.actionId, { projectId, proposal });
      return proposal;
    });
  }

  function process(actionId: string, operation: "confirm" | "reject", editedArgs?: Record<string, unknown>): PreviewResponse {
    const entry = proposals.get(actionId);
    if (!entry) return { status: 404, body: { code: 40401, message: "Action not found." } };
    if (processed.has(actionId)) return { status: 409, body: { code: 40905, message: "This action has already been processed." } };
    if (Date.parse(entry.proposal.expiresAt) <= Date.now()) {
      return { status: 410, body: { code: 41001, message: "This action has expired." } };
    }
    let result: IssueDetail | undefined;
    if (operation === "confirm") {
      const args = { ...entry.proposal.args };
      // Apply only the card's editable fields; keep the proposal's project association.
      for (const field of entry.proposal.editableFields) {
        if (editedArgs && Object.hasOwn(editedArgs, field)) args[field] = editedArgs[field];
      }
      const title = String(args.title ?? "").trim();
      if (!title) return { status: 400, body: { code: 40001, message: "Task title cannot be empty." } };
      const assigneeIds = Array.isArray(args.assigneeIds) ? args.assigneeIds : [];
      result = { id: crypto.randomUUID(), projectId: entry.projectId, title,
        description: String(args.description ?? ""), priority: args.priority as IssueDetail["priority"],
        state: initialTasks[0]?.state, assignees: assigneeIds.map((id) => ({ userId: String(id),
          displayName: id === member.userId ? member.displayName : String(id) })),
        dueDate: typeof args.dueDate === "string" ? args.dueDate : undefined,
        labels: [], activities: [] };
      tasks.push(result);
    }
    processed.add(actionId);
    return { status: 200, body: { actionId, toolId: entry.proposal.toolId,
      summary: entry.proposal.summary, status: operation === "confirm" ? "EXECUTED" : "REJECTED",
      result: result ? { ...result } : undefined } };
  }

  return { propose, process,
    listTasks: (projectId?: string) => tasks.filter((task) => !projectId || task.projectId === projectId),
    getTask: (id: string) => tasks.find((task) => task.id === id) ?? null };
}
