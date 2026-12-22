import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";

import {
  AiStreamError,
  streamAssist,
  type AiStreamDone,
  type AiStreamHandlers,
  type AiStreamMetadata,
} from "./aiApi";

function sseResponse(chunks: string[], status = 200) {
  const encoder = new TextEncoder();
  const stream = new ReadableStream<Uint8Array>({
    start(controller) {
      for (const chunk of chunks) {
        controller.enqueue(encoder.encode(chunk));
      }
      controller.close();
    },
  });
  return new Response(stream, {
    status,
    headers: { "Content-Type": "text/event-stream" },
  });
}

function trackHandlers() {
  const calls = {
    metadata: [] as AiStreamMetadata[],
    deltas: [] as string[],
    done: [] as AiStreamDone[],
  };
  const handlers: AiStreamHandlers = {
    onMetadata: (metadata) => calls.metadata.push(metadata),
    onDelta: (text) => calls.deltas.push(text),
    onDone: (done) => calls.done.push(done),
  };
  return { calls, handlers };
}

beforeEach(() => {
  localStorage.clear();
});

afterEach(() => {
  vi.unstubAllGlobals();
  vi.restoreAllMocks();
});

describe("streamAssist", () => {
  it("calls the metadata, delta, and done handlers in order", async () => {
    vi.stubGlobal(
      "fetch",
      vi.fn().mockResolvedValue(
        sseResponse([
          'event: metadata\ndata: {"conversationId":"conv-1","provider":"ollama","model":"llama3","timeoutSeconds":120}\n\n',
          'event: delta\ndata: {"text":"Hello "}\n\n',
          'event: delta\ndata: {"text":"world"}\n\n',
          'event: done\ndata: {"finishReason":"stop","totalChars":11,"deltaCount":2}\n\n',
        ])
      )
    );

    const { calls, handlers } = trackHandlers();
    await streamAssist({ prompt: "hi" }, handlers);

    expect(calls.metadata).toEqual([
      {
        conversationId: "conv-1",
        provider: "ollama",
        model: "llama3",
        timeoutSeconds: 120,
      },
    ]);
    expect(calls.deltas).toEqual(["Hello ", "world"]);
    expect(calls.done).toEqual([
      { finishReason: "stop", totalChars: 11, deltaCount: 2 },
    ]);
  });

  it("posts JSON with the access token and an SSE accept header", async () => {
    localStorage.setItem("accessToken", "tok-abc");
    const fetchMock = vi.fn().mockResolvedValue(
      sseResponse(['event: done\ndata: {"totalChars":0,"deltaCount":0}\n\n'])
    );
    vi.stubGlobal("fetch", fetchMock);

    await streamAssist({ prompt: "hello", conversationId: "conv-9" }, {});

    expect(fetchMock).toHaveBeenCalledTimes(1);
    const [url, init] = fetchMock.mock.calls[0];
    const options = init as RequestInit;
    expect(String(url)).toContain("/ai/assist/stream");
    expect(options.method).toBe("POST");
    const headers = options.headers as Record<string, string>;
    expect(headers.Authorization).toBe("Bearer tok-abc");
    expect(headers.Accept).toBe("text/event-stream");
    expect(JSON.parse(options.body as string)).toEqual({
      prompt: "hello",
      conversationId: "conv-9",
    });
  });

  it("reassembles frames that are split across network chunks", async () => {
    const frame =
      'event: delta\ndata: {"text":"fragmented"}\n\n' +
      'event: done\ndata: {"totalChars":10,"deltaCount":1}\n\n';
    const split = Math.floor(frame.length / 2);
    vi.stubGlobal(
      "fetch",
      vi.fn().mockResolvedValue(sseResponse([frame.slice(0, split), frame.slice(split)]))
    );

    const { calls, handlers } = trackHandlers();
    await streamAssist({ prompt: "hi" }, handlers);

    expect(calls.deltas).toEqual(["fragmented"]);
    expect(calls.done).toHaveLength(1);
  });

  it("treats a frame with empty data as a no-op", async () => {
    vi.stubGlobal(
      "fetch",
      vi.fn().mockResolvedValue(
        sseResponse([
          "event: keepalive\n\n",
          'event: done\ndata: {"totalChars":0,"deltaCount":0}\n\n',
        ])
      )
    );

    const { calls, handlers } = trackHandlers();
    await streamAssist({ prompt: "hi" }, handlers);

    expect(calls.metadata).toHaveLength(0);
    expect(calls.deltas).toHaveLength(0);
    expect(calls.done).toHaveLength(1);
  });

  it("rejects with an AiStreamError carrying the backend error code", async () => {
    vi.stubGlobal(
      "fetch",
      vi.fn().mockResolvedValue(
        sseResponse([
          'event: error\ndata: {"errorCode":"RATE_LIMITED","message":"Slow down"}\n\n',
        ])
      )
    );

    const { calls, handlers } = trackHandlers();
    const error = await streamAssist({ prompt: "hi" }, handlers).catch(
      (reason) => reason
    );

    expect(error).toBeInstanceOf(AiStreamError);
    expect((error as AiStreamError).message).toBe("Slow down");
    expect((error as AiStreamError).code).toBe("RATE_LIMITED");
    expect(calls.done).toHaveLength(0);
  });

  it("rejects with a readable message for a non-OK response", async () => {
    const body = JSON.stringify({ message: "Backend unavailable" });
    vi.stubGlobal(
      "fetch",
      vi.fn().mockResolvedValue(new Response(body, { status: 503 }))
    );

    const error = await streamAssist({ prompt: "hi" }, {}).catch(
      (reason) => reason
    );

    expect(error).toBeInstanceOf(AiStreamError);
    expect((error as AiStreamError).message).toBe("Backend unavailable");
  });

  it("falls back to a status-based message when the error body is not JSON", async () => {
    vi.stubGlobal(
      "fetch",
      vi.fn().mockResolvedValue(new Response("gateway blew up", { status: 502 }))
    );

    const error = await streamAssist({ prompt: "hi" }, {}).catch(
      (reason) => reason
    );

    expect((error as AiStreamError).message).toBe("Request failed (502)");
  });

  it("clears the token and redirects to login on a 401", async () => {
    localStorage.setItem("accessToken", "tok-expired");
    const originalLocation = window.location;
    const replace = vi.fn();
    Object.defineProperty(window, "location", {
      configurable: true,
      writable: true,
      value: { ...originalLocation, replace },
    });
    try {
      vi.stubGlobal(
        "fetch",
        vi.fn().mockResolvedValue(
          new Response(JSON.stringify({ message: "Invalid Token" }), {
            status: 401,
          })
        )
      );

      const error = await streamAssist({ prompt: "hi" }, {}).catch(
        (reason) => reason
      );

      expect(error).toBeInstanceOf(AiStreamError);
      expect(localStorage.getItem("accessToken")).toBeNull();
      expect(replace).toHaveBeenCalledWith("/login");
    } finally {
      Object.defineProperty(window, "location", {
        configurable: true,
        writable: true,
        value: originalLocation,
      });
    }
  });

  it("rejects when the response body is empty", async () => {
    vi.stubGlobal("fetch", vi.fn().mockResolvedValue(new Response(null, { status: 200 })));

    const error = await streamAssist({ prompt: "hi" }, {}).catch(
      (reason) => reason
    );

    expect(error).toBeInstanceOf(AiStreamError);
    expect((error as AiStreamError).message).toBe(
      "The server returned an empty stream."
    );
  });

  it("rejects when the stream closes before a done event", async () => {
    vi.stubGlobal(
      "fetch",
      vi.fn().mockResolvedValue(
        sseResponse(['event: delta\ndata: {"text":"partial"}\n\n'])
      )
    );

    const error = await streamAssist({ prompt: "hi" }, {}).catch(
      (reason) => reason
    );

    expect(error).toBeInstanceOf(AiStreamError);
    expect((error as AiStreamError).message).toBe(
      "The AI stream closed before completion."
    );
  });
});
