/**
 * Development-only browser fixture. All business/model requests are mocked locally.
 * This entry is separate from index.html and is excluded from the production build.
 */
import { createRoot } from "react-dom/client";
import { createMemoryRouter, RouterProvider } from "react-router-dom";
import request from "../src/utils/request";
import { router } from "../src/router";
import { createPlanningFixture } from "./planningFixture";
import { createUsageFixture } from "./usageFixture";
import "../src/index.css";

const projectId = "11111111-1111-4111-8111-111111111111";
const project2 = "22222222-2222-4222-8222-222222222222";
const workspaceId = "33333333-3333-4333-8333-333333333333";
const taskId = "44444444-4444-4444-8444-444444444444";
const identity = { userId: "55555555-5555-4555-8555-555555555555", displayName: "Demo User", email: "demo@example.invalid", status: "ACTIVE" };
const project = { id: projectId, workspaceId, name: "Demo A Project", identifier: "DEMO", status: "ACTIVE", currentUserRole: "PROJECT_ADMIN" };
const projects = [project, { ...project, id: project2, name: "API Integration Project", identifier: "API" }];
const task = { id: taskId, projectId, title: "Complete the project demo", description: "Verify the four AI entry points and the task confirmation flow.", priority: "HIGH" as const, state: { id: "state-1", name: "In Progress", category: "STARTED" }, assignees: [], labels: [], activities: [] };
const planningFixture = createPlanningFixture([task], identity);
const page = (items: unknown[]) => ({ items, page: 1, size: 50, total: items.length, totalPages: 1, hasNext: false });
request.defaults.adapter = async (config) => {
  const path = config.url ?? "";
  // Keep project-scoped fixtures consistent when navigating between demo projects.
  const requestedProjectId = path.match(/^\/projects\/([^/]+)/)?.[1];
  let data: unknown = page([]);
  if (path === "/auth/me" || path === "/users/me") data = identity;
  else if (path === "/workspaces") data = page([{ id: workspaceId, name: "Demo Workspace", role: "OWNER", currentUserRole: "OWNER" }]);
  else if (path.includes("/workspaces/") && path.endsWith("/projects")) data = page(projects);
  else if (/^\/projects\/[^/]+$/.test(path)) data = projects.find((item) => item.id === requestedProjectId) ?? null;
  // Offer several workflow states without changing the production status selector.
  else if (path.endsWith("/issue-states")) data = [
    { ...task.state, projectId: requestedProjectId, isDefault: true, sortOrder: 0, color: "#2563eb" },
    { id: "state-todo", name: "To Do", category: "UNSTARTED", projectId: requestedProjectId, isDefault: false, sortOrder: 1, color: "#64748b" },
    { id: "state-done", name: "Done", category: "COMPLETED", projectId: requestedProjectId, isDefault: false, sortOrder: 2, color: "#16a34a" },
    { id: "state-cancelled", name: "Cancelled", category: "CANCELLED", projectId: requestedProjectId, isDefault: false, sortOrder: 3, color: "#73788b" },
  ];
  else if (path.endsWith("/issues")) data = page(planningFixture.listTasks(requestedProjectId));
  else if (/^\/issues\/[^/]+$/.test(path)) data = planningFixture.getTask(path.split("/").at(-1)!);
  else if (path.endsWith("/members")) data = page([{ ...identity, id: "member-1", role: "PROJECT_ADMIN" }]);
  else if (path.includes("unread-count")) data = { count: 0 };
  // Project label lists return a plain array, unlike paginated issue/member lists.
  else if (path.endsWith("/issue-labels") || path.endsWith("/labels")) data = [];
  return { config, status: 200, statusText: "OK", headers: {}, data: { code: 0, message: "OK", data } };
};
// Preserve any real login already stored for this origin.
if (!localStorage.getItem("accessToken")) {
  localStorage.setItem("accessToken", "local-preview-only");
  window.addEventListener("pagehide", () => {
    if (localStorage.getItem("accessToken") === "local-preview-only") localStorage.removeItem("accessToken");
  });
}
const usage = { inputCacheHit: 0, inputCacheMiss: 0, output: 0, reasoning: 0 };
const parameters = new URLSearchParams(location.search);
const sampleUsage = createUsageFixture([projectId, project2]);
const json = (data: unknown, status = 200) => new Response(JSON.stringify(data), { status, headers: { "Content-Type": "application/json" } });
window.fetch = async (input, options) => {
  const url = new URL(String(input), location.origin);
  // The shared sidebar reads its profile with fetch instead of the Axios client.
  if (url.pathname === "/api/v1/users/me") return json({ code: 0, message: "OK", data: identity });
  if (url.pathname.includes("/ai/usage/")) {
    if (parameters.get("error") === "usage") return json({ code: 50301, message: "Preview: the usage service is temporarily unavailable." }, 503);
    // Opt in to sample data without losing the taskbook's empty/error preview modes.
    if (parameters.get("usage") === "sample") {
      const data = sampleUsage(url.searchParams);
      if (url.pathname.endsWith("/summary")) return json(data.summary);
      if (url.pathname.endsWith("/timeseries")) return json(data.timeseries);
      return json(data.breakdown);
    }
    const dates = { start: url.searchParams.get("start"), end: url.searchParams.get("end") };
    if (url.pathname.endsWith("/summary")) return json({ ...dates, requests: 0, modelCalls: 0, toolCalls: 0, tokens: usage, estimatedCost: null, currency: "USD" });
    if (url.pathname.endsWith("/timeseries")) return json({ ...dates, points: [] });
    return json({ ...dates, groupBy: url.searchParams.get("group_by"), items: [] });
  }
  if (url.pathname.includes("/ai/actions/")) {
    const actionId = url.pathname.split("/").at(-2)!;
    const editedArgs = options?.body ? JSON.parse(String(options.body)).editedArgs : undefined;
    const response = planningFixture.process(actionId, url.pathname.endsWith("/confirm") ? "confirm" : "reject", editedArgs);
    return json(response.body, response.status);
  }
  if (url.pathname.endsWith("/ai/requests")) {
    const body = JSON.parse(String(options?.body));
    const proposals = body.agentId === "progress" ? [] : planningFixture.propose(body.projectId,
      body.agentId === "planning" ? body.message : "");
    const requestId = crypto.randomUUID();
    const events: { event: string; data: object }[] = [];
    const add = (event: string, data: object) => events.push({ event, data: { requestId, schemaVersion: 1, ...data } });
    add("meta", { conversationId: body.conversationId ?? crypto.randomUUID(), projectId: body.projectId, mode: "auto" });
    const agents = body.agentId ? [body.agentId] : ["risk", "progress", "knowledge"];
    const runs = agents.map((agentId: string) => ({ agentId, agentRunId: crypto.randomUUID() }));
    runs.forEach((run: { agentId: string; agentRunId: string }) => add("agent.started", { ...run, title: ({ risk: "Risk analysis", progress: "Progress summary", knowledge: "Knowledge Q&A", planning: "Task planning" } as Record<string, string>)[run.agentId], renderer: run.agentId === "risk" ? "risk_cards" : "generic" }));
    runs.forEach((run: { agentId: string; agentRunId: string }) => add("tool.called", { ...run, toolId: "list_tasks", summary: "Reading project tasks" }));
    runs.forEach((run: { agentId: string; agentRunId: string }) => add("agent.completed", { ...run, status: "SUCCEEDED", latencyMs: 800, tokens: usage,
      output: run.agentId === "risk" ? { cards: [{ taskId, level: "HIGH", reasons: [{ rule: "DUE_SOON", detail: "The demo task is due soon. Schedule an acceptance review." }], suggestion: "Assign an acceptance review owner", citationIds: ["task-source"] }] } : { summary: "Project data analysis is complete." } }));
    add("synthesis.started", {});
    add("answer", { delta: body.agentId === "planning" ? `${proposals.length} task drafts are ready for review.\n` : "The project demo is in progress.\n" });
    add("answer", { delta: body.agentId === "planning" ? "The drafts reflect the requested project work." : "Confirm the API integration results and schedule a full demo acceptance review." });
    add("citation", { citation: { id: "task-source", kind: "TASK", refId: taskId, title: "Complete the project demo", snippet: "Four AI entry points and the task confirmation flow", link: `/projects/${projectId}/board?issue=${taskId}` } });
    proposals.forEach((proposal) => add("action_proposal", proposal));
    add("done", { status: "SUCCEEDED", tokens: usage });
    const encoder = new TextEncoder();
    return new Response(new ReadableStream({
      async start(controller) {
        for (let i = 0; i < events.length; i++) {
          if (options?.signal?.aborted) { controller.close(); return; }
          await new Promise((resolve) => setTimeout(resolve, 100));
          controller.enqueue(encoder.encode(`id: ${i + 1}\nevent: ${events[i].event}\ndata: ${JSON.stringify(events[i].data)}\n\n`));
        }
        controller.close();
      },
    }), { headers: { "Content-Type": "text/event-stream" } });
  }
  throw new Error(`Unexpected external request blocked by preview fixture: ${url.pathname}`);
};
const previewRouter = createMemoryRouter(router.routes, { initialEntries: [parameters.get("page") ?? "/ai-assistant"] });
createRoot(document.getElementById("root")!).render(<RouterProvider router={previewRouter} />);
