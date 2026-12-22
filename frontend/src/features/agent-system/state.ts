/** 把事件流归并成页面状态。纯函数，便于测试；断线续传时按 seq 去重。 */

import type { ActionProposal, Citation, Notice, ReceivedEvent, RunStatus, TokenUsage } from "./types";

export interface AgentRunView {
  agentRunId: string;
  agentId: string;
  title: string;
  icon?: string | null;
  renderer: string;
  status: "RUNNING" | RunStatus;
  currentStep?: string;
  latencyMs?: number;
  tokens?: TokenUsage;
  output?: Record<string, unknown> | null;
}

export interface RequestView {
  actionMessages?: string[];
  requestId?: string;
  conversationId?: string;
  mode?: string;
  status: "IDLE" | "RUNNING" | RunStatus;
  agents: Record<string, AgentRunView>;
  agentOrder: string[];
  synthesizing: boolean;
  answer: string;
  citations: Citation[];
  notices: Notice[];
  actions: ActionProposal[];
  error?: { code: number; message: string; traceId?: string };
  lastSeq: number;
}

export const initialRequestView: RequestView = {
  status: "IDLE",
  agents: {},
  agentOrder: [],
  synthesizing: false,
  answer: "",
  citations: [],
  notices: [],
  actions: [],
  lastSeq: 0,
};

function updateAgent(state: RequestView, agentRunId: string, patch: Partial<AgentRunView>): RequestView {
  const current = state.agents[agentRunId];
  if (!current) return state;
  return { ...state, agents: { ...state.agents, [agentRunId]: { ...current, ...patch } } };
}

export function reduceEvent(state: RequestView, received: ReceivedEvent): RequestView {
  if (received.seq <= state.lastSeq) return state;
  const next = { ...state, lastSeq: received.seq };
  const { event, data } = received.event;
  switch (event) {
    case "meta":
      return { ...next, requestId: data.requestId, conversationId: data.conversationId, mode: data.mode, status: "RUNNING" };
    case "agent.started":
      return {
        ...next,
        agents: {
          ...next.agents,
          [data.agentRunId]: {
            agentRunId: data.agentRunId,
            agentId: data.agentId,
            title: data.title,
            icon: data.icon,
            renderer: data.renderer,
            status: "RUNNING",
          },
        },
        agentOrder: [...next.agentOrder, data.agentRunId],
      };
    case "tool.called":
      return updateAgent(next, data.agentRunId, { currentStep: data.summary });
    case "tool.completed":
      // A finished tool leaves its agent running while the model processes the result.
      if (next.agents[data.agentRunId]?.status !== "RUNNING") return next;
      return updateAgent(next, data.agentRunId, {
        currentStep: data.status === "SUCCEEDED" ? "Analyzing results..." : "Tool call failed; awaiting agent response...",
      });
    case "agent.progress":
      return updateAgent(next, data.agentRunId, { currentStep: data.message });
    case "agent.completed":
      return updateAgent(next, data.agentRunId, {
        status: data.status,
        latencyMs: data.latencyMs,
        tokens: data.tokens,
        output: data.output,
        currentStep: undefined,
      });
    case "synthesis.started":
      return { ...next, synthesizing: true };
    case "answer":
      return { ...next, answer: next.answer + data.delta };
    case "citation":
      return { ...next, citations: [...next.citations, data.citation] };
    case "notice":
      return { ...next, notices: [...next.notices, data.notice] };
    case "action_proposal":
      return { ...next, actions: [...next.actions, data] };
    case "done":
      return { ...next, status: data.status, synthesizing: false };
    case "error":
      return { ...next, status: "FAILED", synthesizing: false, error: { code: data.code, message: data.message, ...(data.traceId ? { traceId: data.traceId } : {}) } };
    default:
      // 不认识的事件（后端新增）直接忽略，旧前端不会因此出错
      return next;
  }
}
