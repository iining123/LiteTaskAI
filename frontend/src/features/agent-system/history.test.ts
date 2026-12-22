import { expect, it } from "vitest";
import { restoreHistory } from "./history";

it("restores execution metadata and attaches delayed action results to the right request", () => {
  const turns = restoreHistory([
    { messageId: "u1", role: "USER", content: "Create", requestId: "r1", execution: {
      requestId: "r1", status: "SUCCEEDED", citations: [{ id: "s", kind: "TASK", refId: "t", title: "Task", link: "/task" }],
      agents: [{ agentRunId: "a", agentId: "planning", title: "Planning", renderer: "generic", status: "SUCCEEDED" }],
      actions: [{ actionId: "x", toolId: "create_task", summary: "Create", args: {}, editableFields: [], expiresAt: "2099-01-01", status: "EXECUTED", result: { id: "t" } }],
    } },
    { messageId: "a1", role: "ASSISTANT", content: "Please confirm", requestId: "r1" },
    { messageId: "u2", role: "USER", content: "Another question", requestId: "r2" },
    { messageId: "result", role: "ACTION_RESULT", content: "Executed: Create", requestId: "r1" },
  ], "chat");
  expect(turns[0].view.actions[0].status).toBe("EXECUTED");
  expect(turns[0].view.agentOrder).toEqual(["a"]);
  expect(turns[0].view.citations[0].refId).toBe("t");
  expect(turns[0].view.actionMessages).toEqual(["Executed: Create"]);
  expect(turns[1].view.actionMessages).toEqual([]);
});
