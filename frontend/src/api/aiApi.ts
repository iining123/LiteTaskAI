import request from "../utils/request";
import { API_BASE_URL } from "../config/api";

/**
 * AI assistant API client.
 *
 * Long-running AI calls (summarise, generate, breakdown) go through the shared
 * axios client; streaming chat runs over a raw `fetch` against a Server-Sent
 * Events (SSE) endpoint so tokens can be surfaced as they arrive.
 */

export type AiTextResponse = {
  conversationId: string;
  content: string;
  provider: string;
  model: string;
  promptTokens?: number;
  completionTokens?: number;
  totalTokens?: number;
};

export type GeneratedIssueSuggestion = {
  title: string;
  description: string;
  priority?: "LOW" | "MEDIUM" | "HIGH" | "URGENT" | string;
  labels?: string[];
};

export type GenerateIssuesResponse = {
  conversationId: string;
  suggestions: GeneratedIssueSuggestion[];
  provider: string;
  model: string;
  totalTokens?: number;
};

export type AiStreamRequest = {
  prompt: string;
  workspaceId?: string;
  projectId?: string;
  conversationId?: string;
};

export type AiStreamMetadata = {
  conversationId: string;
  provider: string;
  model: string;
  timeoutSeconds: number;
};

export type AiStreamDone = {
  finishReason?: string;
  totalChars: number;
  deltaCount: number;
  totalTokens?: number;
};

export type AiStreamHandlers = {
  onMetadata?: (metadata: AiStreamMetadata) => void;
  onDelta?: (text: string) => void;
  onDone?: (done: AiStreamDone) => void;
};

type AiStreamErrorPayload = {
  errorCode?: string;
  message?: string;
};

/** Error thrown when the AI stream fails, optionally carrying a backend error code. */
export class AiStreamError extends Error {
  code?: string;

  constructor(message: string, code?: string) {
    super(message);
    this.name = "AiStreamError";
    this.code = code;
  }
}

const AI_STREAM_URL = `${API_BASE_URL}/ai/assist/stream`;

/**
 * Parses a single SSE frame (the text between blank-line separators) into its
 * `event` name and joined `data` lines. Assumes the SSE spec shape:
 * `event: ...\n` followed by one or more `data: ...` lines.
 */
function parseSseFrame(frame: string) {
  let event = "message";
  const data: string[] = [];

  for (const line of frame.split("\n")) {
    if (line.startsWith("event:")) {
      event = line.slice(6).trim();
    } else if (line.startsWith("data:")) {
      data.push(line.slice(5).trimStart());
    }
  }

  return { event, data: data.join("\n") };
}

/** Extracts a human-readable message from a non-OK stream response. */
async function readErrorResponse(response: Response) {
  try {
    const body = (await response.json()) as {
      message?: string;
      error?: string;
    };
    return body.message || body.error || `Request failed (${response.status})`;
  } catch {
    return `Request failed (${response.status})`;
  }
}

/**
 * Streams an AI assistant reply over SSE.
 *
 * The `handlers` are invoked as each event arrives (metadata, token deltas,
 * completion). Resolves when the stream finishes cleanly and rejects with an
 * {@link AiStreamError} on transport errors, backend errors, or an unexpected
 * early close. Pass an `AbortSignal` to cancel mid-stream.
 */
export async function streamAssist(
  data: AiStreamRequest,
  handlers: AiStreamHandlers,
  signal?: AbortSignal
) {
  const token = localStorage.getItem("accessToken");
  const response = await fetch(AI_STREAM_URL, {
    method: "POST",
    headers: {
      "Content-Type": "application/json",
      Accept: "text/event-stream",
      "X-Request-Id": crypto.randomUUID?.() ?? `${Date.now()}`,
      ...(token ? { Authorization: `Bearer ${token}` } : {}),
    },
    body: JSON.stringify(data),
    signal,
  });

  if (!response.ok) {
    const errorMessage = await readErrorResponse(response);
    if (response.status === 401) {
      localStorage.removeItem("accessToken");
      if (window.location.pathname !== "/login") {
        window.location.replace("/login");
      }
    }
    throw new AiStreamError(errorMessage);
  }

  if (!response.body) {
    throw new AiStreamError("The server returned an empty stream.");
  }

  const reader = response.body.getReader();
  const decoder = new TextDecoder();
  let buffer = "";
  let completed = false;

  const handleFrame = (rawFrame: string) => {
    const frame = parseSseFrame(rawFrame);
    if (!frame.data) return;

    if (frame.event === "metadata") {
      handlers.onMetadata?.(JSON.parse(frame.data) as AiStreamMetadata);
    } else if (frame.event === "delta") {
      const payload = JSON.parse(frame.data) as { text?: string };
      if (payload.text) handlers.onDelta?.(payload.text);
    } else if (frame.event === "done") {
      completed = true;
      handlers.onDone?.(JSON.parse(frame.data) as AiStreamDone);
    } else if (frame.event === "error") {
      completed = true;
      const payload = JSON.parse(frame.data) as AiStreamErrorPayload;
      throw new AiStreamError(
        payload.message || "AI generation failed.",
        payload.errorCode
      );
    }
  };

  while (true) {
    const { done, value } = await reader.read();
    buffer += decoder.decode(value, { stream: !done });
    buffer = buffer.replace(/\r\n/g, "\n");

    let boundary = buffer.indexOf("\n\n");
    while (boundary >= 0) {
      const frame = buffer.slice(0, boundary);
      buffer = buffer.slice(boundary + 2);
      if (frame.trim()) handleFrame(frame);
      boundary = buffer.indexOf("\n\n");
    }

    if (done) break;
  }

  if (buffer.trim()) handleFrame(buffer);
  if (!completed && !signal?.aborted) {
    throw new AiStreamError("The AI stream closed before completion.");
  }
}

export type BreakdownIssueRequest = {
  hint?: string;
  maxSubIssues?: number;
};

export type BreakdownIssueResponse = {
  conversationId: string;
  issueId: string;
  subIssues: GeneratedIssueSuggestion[];
  provider: string;
  model: string;
  totalTokens?: number;
};

/**
 * Asks the AI to summarise an issue (optionally grounded in its comments).
 * AI endpoints can take a while, hence the generous request timeout.
 */
export const summarizeIssue = (issueId: string, comments?: string) => {
  return request.post(
    `/ai/issues/${issueId}/summarize`,
    { comments: comments || undefined },
    { timeout: 300000 }
  ) as Promise<AiTextResponse>;
};

/** Asks the AI to draft issue suggestions from a natural-language requirement. */
export const generateIssues = (
  projectId: string,
  requirement: string,
  expectedCount?: number
) => {
  return request.post(
    "/ai/issues/generate",
    {
      projectId,
      requirement,
      expectedCount,
    },
    { timeout: 300000 }
  ) as Promise<GenerateIssuesResponse>;
};

/** Asks the AI to break one issue down into smaller suggested sub-issues. */
export const breakdownIssue = (
  issueId: string,
  payload: BreakdownIssueRequest = {}
) => {
  return request.post(`/ai/issues/${issueId}/breakdown`, payload, {
    timeout: 300000,
  }) as Promise<BreakdownIssueResponse>;
};
