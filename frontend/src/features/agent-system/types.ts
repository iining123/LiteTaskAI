/** 与后端 contracts/sse_events.py 对应。只加可选字段；前端忽略不认识的事件类型。 */

export type RunStatus = "SUCCEEDED" | "PARTIAL" | "FAILED" | "CANCELLED";

export interface TokenUsage {
  inputCacheHit: number;
  inputCacheMiss: number;
  output: number;
  reasoning: number;
}

export interface Citation {
  id: string;
  kind: "TASK" | "COMMENT" | "DOCUMENT";
  refId: string;
  title: string;
  snippet?: string | null;
  link: string;
}

export interface Notice {
  kind: "INSUFFICIENT_INFO" | "SCOPE_LIMITED" | "PARTIAL_SOURCE_FAILURE" | "CONFLICT";
  message: string;
}

interface Base {
  requestId: string;
  schemaVersion: number;
}

export type AgentEvent =
  | { event: "meta"; data: Base & { conversationId: string; projectId: string; mode: string } }
  | {
      event: "agent.started";
      data: Base & { agentRunId: string; agentId: string; title: string; icon?: string | null; renderer: string };
    }
  | { event: "tool.called"; data: Base & { agentRunId: string; toolId: string; summary: string } }
  | { event: "tool.completed"; data: Base & { agentRunId: string; toolId: string; status: string; latencyMs: number } }
  | { event: "agent.progress"; data: Base & { agentRunId: string; message: string } }
  | {
      event: "agent.completed";
      data: Base & {
        agentRunId: string;
        status: RunStatus;
        latencyMs: number;
        tokens: TokenUsage;
        output?: Record<string, unknown> | null;
      };
    }
  | { event: "synthesis.started"; data: Base }
  | { event: "answer"; data: Base & { delta: string } }
  | { event: "citation"; data: Base & { citation: Citation } }
  | { event: "notice"; data: Base & { notice: Notice } }
  | { event: "action_proposal"; data: Base & ActionProposal }
  | { event: "done"; data: Base & { status: RunStatus; tokens: TokenUsage } }
  | { event: "error"; data: Base & { code: number; message: string; traceId?: string } };

export interface ActionProposal {
  status?: ActionView["status"];
  result?: Record<string, unknown> | null;
  errorMessage?: string | null;
  actionId: string;
  toolId: string;
  summary: string;
  args: Record<string, unknown>;
  editableFields: string[];
  expiresAt: string;
}

export interface ReceivedEvent {
  seq: number;
  event: AgentEvent;
}

export interface CreateAiRequestBody {
  clientRequestId: string;
  conversationId?: string;
  /** 预留跨项目范围，Demo A 固定为 PROJECT */
  scope?: "PROJECT";
  projectId: string;
  /** 从任务详情、拆解弹窗发起时带上 */
  taskId?: string;
  /** 专门的 AI 按钮直接指定 Agent（progress / planning 等）；不填由编排器自动选择 */
  agentId?: string;
  message: string;
}

/* ---------- 用量看板（后端 contracts/usage_dashboard.py） ---------- */

export type UsageGroupBy = "agent" | "model" | "tool" | "project";

export interface UsageSummaryView {
  start: string;
  end: string;
  requests: number;
  modelCalls: number;
  toolCalls: number;
  tokens: TokenUsage;
  estimatedCost: number | null;
  currency: string;
}

export interface UsagePoint {
  day: string;
  requests: number;
  tokens: TokenUsage;
  estimatedCost: number | null;
}

export interface UsageTimeseriesView {
  start: string;
  end: string;
  points: UsagePoint[];
}

export interface UsageBreakdownItem {
  key: string;
  requests: number;
  calls: number;
  tokens: TokenUsage;
  estimatedCost: number | null;
}

export interface UsageBreakdownView {
  start: string;
  end: string;
  groupBy: UsageGroupBy;
  items: UsageBreakdownItem[];
}

export interface ActionView {
  actionId: string;
  toolId: string;
  summary: string;
  status: "PROPOSED" | "EXECUTING" | "EXECUTED" | "FAILED" | "REJECTED" | "EXPIRED" | "WITHDRAWN";
  result?: Record<string, unknown> | null;
  errorMessage?: string | null;
}
