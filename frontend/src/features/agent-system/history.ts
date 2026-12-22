import type { ConversationMessage } from "./api";
import { initialRequestView, type RequestView } from "./state";

export type HistoryTurn = { id: string; message: string; view: RequestView };

/** Pair delayed action messages with their original request, not the most recent user turn. */
export function restoreHistory(messages: ConversationMessage[], conversationId: string): HistoryTurn[] {
  const turns: HistoryTurn[] = [];
  for (const message of messages) {
    if (message.role === "USER") {
      const saved = message.execution;
      const agents = saved?.agents ?? [];
      turns.push({ id: message.messageId, message: message.content, view: {
        ...initialRequestView, conversationId, requestId: message.requestId ?? saved?.requestId,
        status: saved?.status ?? "SUCCEEDED", citations: saved?.citations ?? [],
        agents: Object.fromEntries(agents.map(agent => [agent.agentRunId, agent])),
        agentOrder: agents.map(agent => agent.agentRunId), actions: saved?.actions ?? [], actionMessages: [],
      } });
    } else {
      const turn = message.requestId
        ? turns.find(item => item.view.requestId === message.requestId) : turns.at(-1);
      if (!turn) continue;
      if (message.role === "ASSISTANT") turn.view.answer += message.content;
      if (message.role === "ACTION_RESULT") turn.view.actionMessages!.push(message.content);
    }
  }
  return turns;
}
