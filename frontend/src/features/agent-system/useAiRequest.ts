import { useCallback, useEffect, useRef, useState } from "react";
import { AiRequestError, createRequest } from "./api";
import { initialRequestView, reduceEvent, type RequestView } from "./state";
import type { CreateAiRequestBody } from "./types";

/** Own one request stream; disconnecting the view does not cancel backend execution. */
export function useAiRequest(scope: string = "") {
  const [view, setView] = useState<RequestView>(initialRequestView);
  const [pending, setPending] = useState(false);
  const lastRequest = useRef<CreateAiRequestBody | null>(null);
  const controller = useRef<AbortController | null>(null);
  const generation = useRef(0);
  const reset = useCallback(() => {
    generation.current++;
    controller.current?.abort();
    controller.current = null;
    lastRequest.current = null;
    setPending(false);
    setView(initialRequestView);
  }, []);
  useEffect(() => {
    reset();
    return () => { controller.current?.abort(); };
  }, [scope, reset]);

  const run = useCallback(async (body: CreateAiRequestBody) => {
    if (controller.current) return;
    const current = ++generation.current;
    const abort = new AbortController();
    controller.current = abort;
    lastRequest.current = body;
    let result: RequestView = { ...initialRequestView, status: "RUNNING" };
    setView(result);
    setPending(true);
    try {
      await createRequest(body, (event) => {
        if (current !== generation.current || abort.signal.aborted) return;
        result = reduceEvent(result, event);
        setView(result);
      }, abort.signal);
      return current === generation.current && !abort.signal.aborted ? result : undefined;
    } catch (error) {
      if (current !== generation.current || abort.signal.aborted) return;
      const failure = {
        code: error instanceof AiRequestError ? error.code ?? 50001 : 50001,
        message: error instanceof Error ? error.message : "AI request failed.",
        // Carry the server trace through to both chat and task-dialog error surfaces.
        traceId: error instanceof AiRequestError ? error.traceId : undefined,
      };
      setView((state) => ({
        ...state, status: "FAILED", synthesizing: false, error: failure,
        agents: Object.fromEntries(Object.entries(state.agents).map(([id, agent]) =>
          [id, agent.status === "RUNNING" ? { ...agent, status: "FAILED" as const, currentStep: undefined } : agent])),
      }));
    } finally {
      if (current === generation.current && !abort.signal.aborted) {
        controller.current = null;
        setPending(false);
      }
    }
  }, []);
  const start = useCallback((body: Omit<CreateAiRequestBody, "clientRequestId">) =>
    run({ ...body, clientRequestId: crypto.randomUUID() }), [run]);
  const retry = useCallback(() => lastRequest.current ? run(lastRequest.current) : Promise.resolve(undefined), [run]);
  return { view, pending, start, retry, reset, canRetry: Boolean(view.error && view.error.code !== 41001) };
}
