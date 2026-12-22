import { render, screen } from "@testing-library/react";
import { describe, expect, it } from "vitest";
import AgentCard from "./components/AgentCard";
import { initialRequestView, reduceEvent, type RequestView } from "./state";
import type { AgentEvent, RunStatus } from "./types";

const base = { requestId: "request-1", schemaVersion: 1 };
const tokens = { inputCacheHit: 0, inputCacheMiss: 10, output: 5, reasoning: 0 };

function apply(state: RequestView, event: AgentEvent): RequestView {
  return reduceEvent(state, { seq: state.lastSeq + 1, event });
}

function started(agentRunId = "run-1"): AgentEvent {
  return { event: "agent.started", data: { ...base, agentRunId, agentId: "progress",
    title: "Progress", renderer: "generic" } };
}

function called(summary = "Reading project tasks", agentRunId = "run-1"): AgentEvent {
  return { event: "tool.called", data: { ...base, agentRunId, toolId: "list_tasks", summary } };
}

function toolCompleted(status = "SUCCEEDED", agentRunId = "run-1"): AgentEvent {
  return { event: "tool.completed", data: { ...base, agentRunId, toolId: "list_tasks", status, latencyMs: 20 } };
}

function agentCompleted(status: RunStatus = "SUCCEEDED"): AgentEvent {
  return { event: "agent.completed", data: { ...base, agentRunId: "run-1", status,
    latencyMs: 100, tokens, output: { summary: "Tasks reviewed" } } };
}

function reading(): RequestView {
  return apply(apply({ ...initialRequestView, status: "RUNNING" }, started()), called());
}

describe("tool completion state", () => {
  it("changes the step after a tool completes and finishes only when the agent completes", () => {
    const before = reading();
    expect(before.agents["run-1"].currentStep).toBe("Reading project tasks");
    const analyzing = apply(before, toolCompleted());
    expect(analyzing.agents["run-1"]).toMatchObject({ status: "RUNNING", currentStep: "Analyzing results..." });
    expect(analyzing.status).toBe("RUNNING");
    // Reducer updates must not mutate the preceding event snapshot.
    expect(before.agents["run-1"].currentStep).toBe("Reading project tasks");
    const finished = apply(analyzing, agentCompleted());
    expect(finished.agents["run-1"]).toMatchObject({ status: "SUCCEEDED", latencyMs: 100, tokens });
    expect(finished.agents["run-1"].currentStep).toBeUndefined();
  });

  it("shows a failed tool without declaring the agent or request failed", () => {
    const view = apply(reading(), toolCompleted("FAILED"));
    expect(view.agents["run-1"]).toMatchObject({ status: "RUNNING", currentStep: "Tool call failed; awaiting agent response..." });
    expect(view.status).toBe("RUNNING");
    expect(view.error).toBeUndefined();
  });

  it("replaces the completion hint when the next tool starts", () => {
    const view = apply(apply(reading(), toolCompleted()), called("Reading task history"));
    expect(view.agents["run-1"].currentStep).toBe("Reading task history");
  });

  it("allows subsequent agent progress to replace the completion hint", () => {
    const view = apply(apply(reading(), toolCompleted()), { event: "agent.progress",
      data: { ...base, agentRunId: "run-1", message: "Comparing deadlines" } });
    expect(view.agents["run-1"].currentStep).toBe("Comparing deadlines");
  });

  it("updates only the matching agent when multiple agents are running", () => {
    let view = apply(reading(), started("run-2"));
    view = apply(view, called("Reading project members", "run-2"));
    const other = view.agents["run-2"];
    view = apply(view, toolCompleted());
    expect(view.agents["run-1"].currentStep).toBe("Analyzing results...");
    expect(view.agents["run-2"]).toBe(other);
    expect(view.agents["run-2"].currentStep).toBe("Reading project members");
  });

  it("ignores duplicate and older completion events", () => {
    const view = apply(reading(), toolCompleted());
    for (const seq of [view.lastSeq, view.lastSeq - 1]) {
      expect(reduceEvent(view, { seq, event: toolCompleted("FAILED") })).toBe(view);
    }
  });

  it("does not create a card for an unknown agent run", () => {
    const before = reading();
    const view = apply(before, toolCompleted("SUCCEEDED", "unknown-run"));
    expect(view.agents).toBe(before.agents);
    expect(view.agents["unknown-run"]).toBeUndefined();
  });

  it.each<RunStatus>(["SUCCEEDED", "PARTIAL", "FAILED", "CANCELLED"])(
    "does not restore a running hint after an agent is %s", (status) => {
      const before = apply(reading(), agentCompleted(status));
      const view = apply(before, toolCompleted());
      expect(view.agents["run-1"]).toBe(before.agents["run-1"]);
      expect(view.agents["run-1"].currentStep).toBeUndefined();
    },
  );
});

describe("AgentCard event rendering", () => {
  it("visibly transitions from reading to analyzing to completed", () => {
    let view = reading();
    const { rerender } = render(<AgentCard run={view.agents["run-1"]} />);
    expect(screen.getByText("Reading project tasks")).toBeVisible();
    view = apply(view, toolCompleted());
    rerender(<AgentCard run={view.agents["run-1"]} />);
    expect(screen.queryByText("Reading project tasks")).not.toBeInTheDocument();
    expect(screen.getByText("Analyzing results...")).toBeVisible();
    expect(screen.getByText("Running")).toBeVisible();
    view = apply(view, agentCompleted());
    rerender(<AgentCard run={view.agents["run-1"]} />);
    expect(screen.queryByText("Analyzing results...")).not.toBeInTheDocument();
    expect(screen.getByText("Completed")).toBeVisible();
  });

  it("renders a failed-tool hint while the agent continues running", () => {
    const view = apply(reading(), toolCompleted("FAILED"));
    render(<AgentCard run={view.agents["run-1"]} />);
    expect(screen.getByText("Tool call failed; awaiting agent response...")).toBeVisible();
    expect(screen.getByText("Running")).toBeVisible();
    expect(screen.queryByText("Failed", { exact: true })).not.toBeInTheDocument();
  });

  it("shows Failed without a result expander even if the failed event contains leftover output", () => {
    const view = apply(reading(), agentCompleted("FAILED"));
    render(<AgentCard run={view.agents["run-1"]} />);
    expect(screen.getByText("Failed", { exact: true })).toBeVisible();
    expect(screen.queryByText("Analysis results")).not.toBeInTheDocument();
    expect(screen.queryByText("Running")).not.toBeInTheDocument();
  });

  it("retains the result expander for a partial agent with valid output", () => {
    const view = apply(reading(), agentCompleted("PARTIAL"));
    render(<AgentCard run={view.agents["run-1"]} />);
    expect(screen.getByText("Partially completed")).toBeVisible();
    expect(screen.getByText("Analysis results")).toBeVisible();
  });
});
