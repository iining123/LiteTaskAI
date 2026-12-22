import { beforeEach, describe, expect, it, vi } from "vitest";
import { AiRequestError, confirmAction, createRequest, getUsageBreakdown, getUsageSummary, getUsageTimeseries, rejectAction } from "./api";

const usage = { inputCacheHit: 0, inputCacheMiss: 0, output: 0, reasoning: 0 };
const base = { requestId: "request-1", schemaVersion: 1 };
const body = { clientRequestId: "client-1", projectId: "project-1", message: "Project risks" };
const fetchMock = vi.fn<typeof fetch>();
it.each(["http", "sse"])("preserves billing refusal codes and trace IDs from %s", async transport => {
  fetchMock.mockResolvedValue(transport === "http"
    ? new Response(JSON.stringify({ code: 40201, message: "Quota reached", traceId: "billing-trace" }), { status: 402 })
    : stream(event(1, "error", { code: 42902, message: "Workspace busy", traceId: "billing-trace" })));
  await expect(createRequest(body, vi.fn())).rejects.toMatchObject({ code: transport === "http" ? 40201 : 42902, traceId: "billing-trace" });
});
function event(seq: number, name: string, data: object) {
  return `id: ${seq}\r\nevent: ${name}\r\ndata: ${JSON.stringify({ ...base, ...data })}\r\n\r\n`;
}
function stream(text: string, chunkSize = 3) {
  const bytes = new TextEncoder().encode(text);
  return new Response(new ReadableStream({
    start(controller) {
      for (let i = 0; i < bytes.length; i += chunkSize) controller.enqueue(bytes.slice(i, i + chunkSize));
      controller.close();
    },
  }), { headers: { "Content-Type": "text/event-stream" } });
}
beforeEach(() => {
  vi.stubGlobal("fetch", fetchMock);
  fetchMock.mockReset();
  localStorage.setItem("accessToken", "test-token");
});
describe("AI request transport", () => {
  it("reads fragmented UTF-8 and CRLF frames, skips heartbeats and unknown events", async () => {
    fetchMock.mockResolvedValue(stream(": ping\r\n\r\nevent: future\r\ndata: invalid JSON\r\n\r\n"
      + event(1, "meta", { conversationId: "conversation-1", projectId: "project-1", mode: "auto" })
      + event(2, "answer", { delta: "\u4f60\u597d\uff0c\u9879\u76ee" })
      + event(3, "done", { status: "SUCCEEDED", tokens: usage })));
    const receive = vi.fn();
    await createRequest(body, receive);
    expect(receive.mock.calls.map(([item]) => item.event.event)).toEqual(["meta", "answer", "done"]);
    expect(receive.mock.calls[1][0].event.data.delta).toBe("\u4f60\u597d\uff0c\u9879\u76ee");
    expect(receive.mock.calls[1][0].seq).toBe(2);
    const options = fetchMock.mock.calls[0][1]!;
    expect(options.method).toBe("POST");
    expect(JSON.parse(options.body as string)).toEqual(body);
    expect(options.headers).toMatchObject({ Authorization: "Bearer test-token", Accept: "text/event-stream" });
  });
  it("joins multiline SSE data", async () => {
    const data = JSON.stringify({ ...base, delta: "text" }, null, 2).split("\n").map((line) => "data: " + line).join("\n");
    fetchMock.mockResolvedValue(stream(`id: 1\nevent: answer\n${data}\n\n` + event(2, "done", { status: "PARTIAL", tokens: usage })));
    const receive = vi.fn();
    await createRequest(body, receive);
    expect(receive.mock.calls[0][0].event.data.delta).toBe("text");
  });
  it("rejects early EOF rather than marking an incomplete answer successful", async () => {
    fetchMock.mockResolvedValue(stream(event(1, "answer", { delta: "partial" })));
    await expect(createRequest(body, vi.fn())).rejects.toThrow("The connection ended early");
  });
  it("surfaces JSON errors before a stream opens", async () => {
    fetchMock.mockResolvedValue(new Response(JSON.stringify({ code: 42901, message: "Too many requests" }), { status: 429 }));
    await expect(createRequest(body, vi.fn())).rejects.toMatchObject({ code: 42901, message: "Too many requests" });
  });
  it("delivers a stream error and rejects with its backend code", async () => {
    fetchMock.mockResolvedValue(stream(event(1, "error", { code: 50301, message: "Model unavailable" })));
    const receive = vi.fn();
    await expect(createRequest(body, receive)).rejects.toBeInstanceOf(AiRequestError);
    expect(receive.mock.calls[0][0].event.data.code).toBe(50301);
  });
  it("rejects known events with malformed fields", async () => {
    fetchMock.mockResolvedValue(stream(event(1, "action_proposal", { summary: "missing fields" })));
    await expect(createRequest(body, vi.fn())).rejects.toThrow("Invalid fields");
  });
});
describe("action and usage requests", () => {
  it("confirms through the action endpoint with edited arguments and accepts direct JSON", async () => {
    const action = { actionId: "action-1", status: "EXECUTED", toolId: "create_task", summary: "Create task", result: { id: "task-1" } };
    fetchMock.mockImplementation(async () => new Response(JSON.stringify(action)));
    expect(await confirmAction("action-1", { title: "Updated" })).toEqual(action);
    expect(fetchMock.mock.calls[0][0]).toContain("/ai/actions/action-1/confirm");
    expect(JSON.parse(fetchMock.mock.calls[0][1]!.body as string)).toEqual({ editedArgs: { title: "Updated" } });
    await confirmAction("action-1");
    expect(fetchMock.mock.calls[1][1]!.body).toBe("{}");
  });
  it("rejects without invoking the confirmation endpoint", async () => {
    fetchMock.mockResolvedValue(new Response(JSON.stringify({ status: "REJECTED" })));
    await rejectAction("action-1");
    expect(fetchMock.mock.calls[0][0]).toContain("/action-1/reject");
    expect(fetchMock.mock.calls[0][1]!.body).toBeUndefined();
  });
  it("uses backend snake_case queries for all three usage endpoints", async () => {
    const range = { start: "2026-10-01", end: "2026-10-12", projectId: "11111111-1111-4111-8111-111111111111" };
    fetchMock.mockImplementation(async (input) => {
      const url = new URL(String(input));
      const dates = { start: range.start, end: range.end };
      const response = url.pathname.endsWith("/summary")
        ? { ...dates, requests: 0, modelCalls: 0, toolCalls: 0, tokens: usage, estimatedCost: null, currency: "CNY" }
        : url.pathname.endsWith("/timeseries") ? { ...dates, points: [] }
          : { ...dates, groupBy: url.searchParams.get("group_by"), items: [] };
      return new Response(JSON.stringify(response));
    });
    await getUsageSummary(range);
    await getUsageTimeseries(range);
    await getUsageBreakdown(range, "model");
    for (const [url] of fetchMock.mock.calls) {
      const query = new URL(String(url)).searchParams;
      expect(query.get("project_id")).toBe(range.projectId);
      expect(query.has("projectId")).toBe(false);
    }
    expect(new URL(String(fetchMock.mock.calls[2][0])).searchParams.get("group_by")).toBe("model");
    await getUsageSummary({ start: range.start, end: range.end });
    expect(new URL(String(fetchMock.mock.calls[3][0])).searchParams.has("project_id")).toBe(false);
  });
});

describe("usage dashboard contract transport", () => {
  const range = { start: "2026-10-01", end: "2026-10-13" };
  const summary = { ...range, requests: 0, modelCalls: 0, toolCalls: 0, tokens: usage, estimatedCost: null, currency: "CNY" };
  const timeseries = { ...range, points: [{ day: "2026-10-01", requests: 2, tokens: usage, estimatedCost: null }] };
  const breakdown = { ...range, groupBy: "agent", items: [{ key: "risk", requests: 2, calls: 3, tokens: usage, estimatedCost: null }] };

  // Mock only HTTP responses; these assertions execute the production API wrappers.
  it.each([
    { endpoint: "summary", invoke: () => getUsageSummary(range), response: summary },
    { endpoint: "timeseries", invoke: () => getUsageTimeseries(range), response: timeseries },
    { endpoint: "breakdown", invoke: () => getUsageBreakdown(range, "agent"), response: breakdown },
  ])("reads direct camelCase $endpoint JSON with authentication and date filters", async ({ endpoint, invoke, response }) => {
    fetchMock.mockImplementation(async () => new Response(JSON.stringify(response)));
    expect(await invoke()).toEqual(response);
    const [input, options] = fetchMock.mock.calls[0];
    const url = new URL(String(input));
    expect(url.pathname).toBe(`/api/v1/ai/usage/${endpoint}`);
    expect(url.searchParams.get("start")).toBe(range.start);
    expect(url.searchParams.get("end")).toBe(range.end);
    expect(url.searchParams.has("project_id")).toBe(false);
    expect(url.searchParams.has("group_by")).toBe(endpoint === "breakdown");
    expect(options?.method ?? "GET").toBe("GET");
    expect(options?.body).toBeUndefined();
    expect(options?.headers).toMatchObject({ Accept: "application/json", Authorization: "Bearer test-token" });
    expect(new Headers(options?.headers).get("X-Request-Id")).toBeTruthy();
  });
  it.each(["agent", "model"] as const)("sends group_by=%s and the selected project UUID without camelCase query names", async (groupBy) => {
    fetchMock.mockImplementation(async () => new Response(JSON.stringify({ ...breakdown, groupBy })));
    const projectId = "11111111-1111-4111-8111-111111111111";
    await getUsageBreakdown({ ...range, projectId }, groupBy);
    const query = new URL(String(fetchMock.mock.calls[0][0])).searchParams;
    expect(query.get("project_id")).toBe(projectId);
    expect(query.get("group_by")).toBe(groupBy);
    expect(query.has("projectId")).toBe(false);
    expect(query.has("groupBy")).toBe(false);
  });
  it("preserves null and known-zero costs without unwrapping or inventing values", async () => {
    fetchMock.mockImplementationOnce(async () => new Response(JSON.stringify(summary)))
      .mockImplementationOnce(async () => new Response(JSON.stringify({ ...summary, estimatedCost: 0 })));
    expect((await getUsageSummary(range)).estimatedCost).toBeNull();
    expect((await getUsageSummary(range)).estimatedCost).toBe(0);
  });
  it.each([
    { endpoint: "summary", invoke: () => getUsageSummary(range) },
    { endpoint: "timeseries", invoke: () => getUsageTimeseries(range) },
    { endpoint: "breakdown", invoke: () => getUsageBreakdown(range, "model") },
  ])("propagates $endpoint HTTP errors instead of returning empty usage", async ({ invoke }) => {
    fetchMock.mockImplementation(async () => new Response(JSON.stringify({ code: 50301, message: "Usage unavailable" }), { status: 503 }));
    await expect(invoke()).rejects.toMatchObject({ code: 50301, message: "Usage unavailable" });
  });
});
