/**
 * Multi-Agent API. All requests go through the Gateway (/api/v1/ai/...).
 * Read SSE with fetch: EventSource supports neither POST nor Authorization headers.
 * Reconnection and cancellation are reserved but not implemented in Demo A.
 */

import { API_BASE_URL } from "../../config/api";
import type {
  ActionView,
  AgentEvent,
  CreateAiRequestBody,
  ReceivedEvent,
  UsageBreakdownView,
  UsageGroupBy,
  UsageSummaryView,
  UsageTimeseriesView,
} from "./types";

export type OnEvent = (received: ReceivedEvent) => void;

export class AiRequestError extends Error {
  readonly code?: number;
  readonly traceId?: string;
  constructor(message: string, code?: number, traceId?: string) {
    super(message);
    this.code = code;
    this.traceId = traceId;
    this.name = "AiRequestError";
  }
}

function authHeaders(): Record<string, string> {
  const token = localStorage.getItem("accessToken");
  return {
    "X-Request-Id": crypto.randomUUID(),
    ...(token ? { Authorization: `Bearer ${token}` } : {}),
  };
}

async function checkResponse(response: Response): Promise<void> {
  if (response.ok) return;
  const body = await response.json().catch(() => null) as { code?: number; message?: string; error?: string; traceId?: string } | null;
  if (response.status === 401) {
    localStorage.removeItem("accessToken");
    if (window.location.pathname !== "/login") window.location.replace("/login");
  }
  throw new AiRequestError(body?.message || body?.error || `Request failed (${response.status})`, body?.code, body?.traceId || response.headers.get("X-Trace-Id") || undefined);
}

const eventNames = new Set([
  "meta", "agent.started", "tool.called", "tool.completed", "agent.progress", "agent.completed",
  "synthesis.started", "answer", "citation", "notice", "action_proposal", "done", "error",
]);

function validateEvent(name: string, data: Record<string, unknown>) {
  const strings = (...fields: string[]) => fields.every((field) => typeof data[field] === "string");
  const object = (value: unknown): value is Record<string, unknown> => Boolean(value && typeof value === "object" && !Array.isArray(value));
  const usage = () => {
    const tokens = data.tokens;
    return object(tokens) && ["inputCacheHit", "inputCacheMiss", "output", "reasoning"].every((key) => typeof tokens[key] === "number");
  };
  let valid = true;
  if (name.startsWith("agent.") || name.startsWith("tool.")) valid = strings("agentRunId");
  if (name === "meta") valid = strings("conversationId", "projectId", "mode");
  if (name === "agent.started") valid = valid && strings("agentId", "title", "renderer");
  if (name === "agent.progress") valid = valid && strings("message");
  if (name === "tool.called") valid = valid && strings("toolId", "summary");
  if (name === "tool.completed") valid = valid && strings("toolId", "status") && typeof data.latencyMs === "number";
  if (name === "agent.completed" || name === "done") {
    valid = valid && ["SUCCEEDED", "PARTIAL", "FAILED", "CANCELLED"].includes(String(data.status)) && usage();
    if (name === "agent.completed") valid = valid && typeof data.latencyMs === "number" && (data.output == null || object(data.output));
  }
  if (name === "answer") valid = strings("delta");
  if (name === "error") valid = strings("message") && typeof data.code === "number";
  if (name === "citation") {
    const citation = data.citation;
    valid = object(citation) && ["id", "kind", "refId", "title", "link"].every((key) => typeof citation[key] === "string");
  }
  if (name === "notice") valid = object(data.notice) && typeof data.notice.message === "string" && typeof data.notice.kind === "string";
  if (name === "action_proposal") valid = strings("actionId", "toolId", "summary", "expiresAt") && object(data.args)
    && Array.isArray(data.editableFields) && data.editableFields.every((field) => typeof field === "string") && Number.isFinite(Date.parse(String(data.expiresAt)));
  if (!valid) throw new AiRequestError(`Invalid fields for event ${name}`);
}

export async function createRequest(body: CreateAiRequestBody, onEvent: OnEvent, signal?: AbortSignal): Promise<void> {
  const response = await fetch(`${API_BASE_URL}/ai/requests`, {
    method: "POST",
    headers: { ...authHeaders(), "Content-Type": "application/json", Accept: "text/event-stream" },
    body: JSON.stringify(body),
    signal,
  });
  await checkResponse(response);
  if (!response.body || !response.headers.get("content-type")?.includes("text/event-stream")) {
    throw new AiRequestError("The server did not return a valid event stream");
  }
  const reader = response.body.getReader();
  const decoder = new TextDecoder();
  let buffer = "";
  let finished = false;

  function dispatch(frame: string) {
    let name = "message";
    let id = "";
    const lines: string[] = [];
    for (const line of frame.split(/\r?\n/)) {
      if (line.startsWith("event:")) name = line.slice(6).trim();
      if (line.startsWith("id:")) id = line.slice(3).trim();
      if (line.startsWith("data:")) lines.push(line.slice(5).replace(/^ /, ""));
    }
    // Heartbeats and future event types never create cards or progress.
    if (!eventNames.has(name) || lines.length === 0) return;
    const seq = Number(id);
    if (!id || !Number.isSafeInteger(seq) || seq < 1) throw new AiRequestError("Invalid event sequence");
    let data: Record<string, unknown>;
    try { data = JSON.parse(lines.join("\n")); }
    catch { throw new AiRequestError("Invalid event data format"); }
    if (!data || typeof data !== "object" || typeof data.requestId !== "string" || typeof data.schemaVersion !== "number") {
      throw new AiRequestError("The event is missing its request ID or schema version");
    }
    validateEvent(name, data);
    onEvent({ seq, event: { event: name, data } as unknown as AgentEvent });
    // Preserve tracing for streamed refusals as well as HTTP errors.
    if (name === "error") throw new AiRequestError(String(data.message || "AI request failed."), Number(data.code), typeof data.traceId === "string" ? data.traceId : undefined);
    if (name === "done") finished = true;
  }

  try {
    while (!finished) {
      const chunk = await reader.read();
      buffer += decoder.decode(chunk.value, { stream: !chunk.done });
      // Keep partial frames and UTF-8 characters until the next network chunk.
      let separator = /\r?\n\r?\n/.exec(buffer);
      while (separator && !finished) {
        dispatch(buffer.slice(0, separator.index));
        buffer = buffer.slice(separator.index + separator[0].length);
        separator = /\r?\n\r?\n/.exec(buffer);
      }
      if (chunk.done) {
        if (!finished && buffer.trim()) dispatch(buffer);
        if (!finished) throw new AiRequestError("The connection ended early. Retry the same request.");
        break;
      }
    }
  } finally {
    await reader.cancel().catch(() => undefined);
    reader.releaseLock();
  }
}

export async function resumeEvents(
  _requestId: string,
  _lastSeq: number,
  _onEvent: OnEvent,
  _signal?: AbortSignal,
): Promise<void> {
  // Reserved by the frozen contract; Demo A does not implement reconnection.
  void [_requestId, _lastSeq, _onEvent, _signal];
  throw new Error("TODO: GET /api/v1/ai/requests/{id}/events, with Last-Event-ID");
}

export async function cancelRequest(_requestId: string): Promise<void> {
  void _requestId;
  throw new Error("TODO: POST /api/v1/ai/requests/{id}/cancel");
}

export async function confirmAction(actionId: string, editedArgs?: Record<string, unknown>): Promise<ActionView> {
  return postAction(actionId, "confirm", { editedArgs });
}

export async function rejectAction(actionId: string): Promise<ActionView> {
  return postAction(actionId, "reject");
}

async function postAction(actionId: string, operation: string, body?: { editedArgs?: Record<string, unknown> }): Promise<ActionView> {
  const response = await fetch(`${API_BASE_URL}/ai/actions/${encodeURIComponent(actionId)}/${operation}`, {
    method: "POST",
    headers: { ...authHeaders(), "Content-Type": "application/json", Accept: "application/json" },
    body: body ? JSON.stringify(body) : undefined,
  });
  await checkResponse(response);
  return response.json() as Promise<ActionView>;
}

/* ---------- Usage dashboard: GET /api/v1/ai/usage/...?start=YYYY-MM-DD&end=YYYY-MM-DD[&project_id=] ---------- */

export interface UsageRange {
  start: string;
  end: string;
  projectId?: string;
}

async function fetchUsage<T>(endpoint: string, { start, end, projectId }: UsageRange, groupBy?: UsageGroupBy): Promise<T> {
  // Adapt frontend camelCase names to the current backend query parameters.
  const params = new URLSearchParams({ start, end });
  if (groupBy) params.set("group_by", groupBy);
  if (projectId) params.set("project_id", projectId);

  const response = await fetch(`${API_BASE_URL}/ai/usage/${endpoint}?${params.toString()}`, {
    headers: {
      Accept: "application/json",
      ...authHeaders(),
    },
  });

  await checkResponse(response);

  // ai-orchestrator returns the usage view directly, without the Java API envelope.
  return response.json() as Promise<T>;
}

export async function getUsageSummary(range: UsageRange): Promise<UsageSummaryView> {
  return fetchUsage<UsageSummaryView>("summary", range);
}

export async function getUsageTimeseries(range: UsageRange): Promise<UsageTimeseriesView> {
  return fetchUsage<UsageTimeseriesView>("timeseries", range);
}

export async function getUsageBreakdown(range: UsageRange, groupBy: UsageGroupBy): Promise<UsageBreakdownView> {
  return fetchUsage<UsageBreakdownView>("breakdown", range, groupBy);
}

export interface ConversationSummary { conversationId: string; title: string }
export interface ConversationMessage {
  messageId: string; role: string; content: string; requestId?: string | null;
  execution?: {
    requestId: string; status: import("./state").RequestView["status"];
    citations: import("./types").Citation[];
    agents: import("./state").AgentRunView[];
    actions: import("./types").ActionProposal[];
  } | null;
}
export async function listConversations(projectId: string): Promise<ConversationSummary[]> {
  const response = await fetch(`${API_BASE_URL}/ai/conversations?project_id=${encodeURIComponent(projectId)}`, { headers: authHeaders() });
  await checkResponse(response); return response.json();
}
export async function getConversationMessages(id: string): Promise<ConversationMessage[]> {
  const response = await fetch(`${API_BASE_URL}/ai/conversations/${encodeURIComponent(id)}/messages?limit=200`, { headers: authHeaders() });
  await checkResponse(response); return response.json();
}

export async function deleteConversation(id: string): Promise<void> {
  const response = await fetch(`${API_BASE_URL}/ai/conversations/${encodeURIComponent(id)}`, {
    method: "DELETE", headers: authHeaders(),
  });
  await checkResponse(response);
}
