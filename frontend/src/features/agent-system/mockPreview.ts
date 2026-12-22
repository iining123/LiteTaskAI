import { initialRequestView, reduceEvent, type RequestView } from "./state";
import type { AgentEvent } from "./types";

export type MockPhase = "reading" | "analyzing" | "completed";
export type MockScenario = "success" | "tool-failure" | "agent-failure";

/** Feed synthetic events through the production reducer, never through business APIs. */
export function createMockPreview(phase: MockPhase, scenario: MockScenario): RequestView {
  const base = { requestId: "mock-progress-request", schemaVersion: 1 };
  const agentRunId = "mock-progress-run";
  const tokens = { inputCacheHit: 0, inputCacheMiss: 100, output: 30, reasoning: 0 };
  const status = scenario === "success" ? "SUCCEEDED" : scenario === "agent-failure" ? "FAILED" : "PARTIAL";
  const answer = scenario === "success"
    ? "Six project tasks reviewed. One task is overdue."
    : "Project Demo workspace is available. Task progress could not be determined.";
  const events: AgentEvent[] = [
    { event: "meta", data: { ...base, conversationId: "mock-conversation", projectId: "mock-project", mode: "DIRECT" } },
    { event: "agent.started", data: { ...base, agentRunId, agentId: "progress", title: "Progress", renderer: "generic" } },
  ];
  if (scenario === "tool-failure") {
    // Partial previews keep project information from a successful simulated tool.
    events.push(
      { event: "tool.called", data: { ...base, agentRunId, toolId: "get_project", summary: "Reading project info" } },
      { event: "tool.completed", data: { ...base, agentRunId, toolId: "get_project", status: "SUCCEEDED", latencyMs: 80 } },
    );
  }
  events.push({ event: "tool.called", data: { ...base, agentRunId, toolId: "list_tasks", summary: "Reading project tasks" } });
  if (phase !== "reading") {
    events.push({ event: "tool.completed", data: { ...base, agentRunId, toolId: "list_tasks",
      status: scenario === "success" ? "SUCCEEDED" : "FAILED", latencyMs: 120 } });
  }
  if (phase === "completed") {
    const output = status === "FAILED" ? null : scenario === "success" ? { summary: answer }
      : { summary: answer, insufficient: ["Task progress data is unavailable."] };
    events.push({ event: "agent.completed", data: { ...base, agentRunId, status, latencyMs: 6000, tokens, output } });
    if (status === "FAILED") {
      // A request failure ends with error, not a fabricated answer or successful done.
      events.push({ event: "error", data: { ...base, code: 50001,
        message: "The agent could not complete the analysis. Please try again." } });
    } else {
      events.push(
        { event: "answer", data: { ...base, delta: answer } },
        { event: "done", data: { ...base, status, tokens } },
      );
    }
  }
  return events.reduce((view, event, index) => reduceEvent(view, { seq: index + 1, event }), initialRequestView);
}
