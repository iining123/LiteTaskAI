import { act, renderHook } from "@testing-library/react";
import { beforeEach, expect, it, vi } from "vitest";
import { AiRequestError, createRequest } from "./api";
import { useAiRequest } from "./useAiRequest";
vi.mock("./api", async (original) => ({ ...await original<typeof import("./api")>(), createRequest: vi.fn() }));
beforeEach(() => { vi.mocked(createRequest).mockReset(); });
it("retries the same clientRequestId and gives a new question a new id", async () => {
  vi.mocked(createRequest).mockRejectedValue(new AiRequestError("connection failed"));
  const { result } = renderHook(() => useAiRequest("project-1"));
  await act(async () => { await result.current.start({ projectId: "project-1", message: "first" }); });
  expect(result.current.view.status).toBe("FAILED");
  const first = vi.mocked(createRequest).mock.calls[0][0];
  await act(async () => { await result.current.retry(); });
  expect(vi.mocked(createRequest).mock.calls[1][0].clientRequestId).toBe(first.clientRequestId);
  await act(async () => { await result.current.start({ projectId: "project-1", message: "second" }); });
  expect(vi.mocked(createRequest).mock.calls[2][0].clientRequestId).not.toBe(first.clientRequestId);
});
it("isolates scopes and ignores events from a disconnected old stream", async () => {
  let deliver: Parameters<typeof createRequest>[1] | undefined;
  let finish: (() => void) | undefined;
  vi.mocked(createRequest).mockImplementation((_body, onEvent) => {
    deliver = onEvent;
    return new Promise<void>((resolve) => { finish = resolve; });
  });
  const { result, rerender } = renderHook(({ scope }) => useAiRequest(scope), { initialProps: { scope: "project-1" } });
  let running: Promise<unknown> | undefined;
  act(() => { running = result.current.start({ projectId: "project-1", message: "first" }); });
  const signal = vi.mocked(createRequest).mock.calls[0][2];
  rerender({ scope: "project-2" });
  expect(signal?.aborted).toBe(true);
  act(() => { deliver?.({ seq: 1, event: { event: "answer", data: { requestId: "old", schemaVersion: 1, delta: "old answer" } } }); });
  expect(result.current.view.answer).toBe("");
  await act(async () => { finish?.(); await running; });
});
