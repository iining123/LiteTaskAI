import { Button } from "antd";
import { ReloadOutlined } from "@ant-design/icons";
import type { RequestView } from "../state";
import type { ActionView } from "../types";
import type { LoadedTask } from "../renderers/registry";
import AgentPanel from "./AgentPanel";
import AnswerView from "./AnswerView";
import ConfirmCard from "./ConfirmCard";
import TaskProposalList from "./TaskProposalList";
import styles from "../AgentSystem.module.css";
import AiFailure from "../../billing/AiFailure";

/** Shared result surface for chat, summaries, and task planning dialogs. */
export default function AiResult({ view, pending, onRetry, onExecuted, projectId, loadedTasks, onActionProcessed, actionPresentation = "cards", hideSourceSnippets }: {
  view: RequestView; pending: boolean; onRetry?: () => void; onExecuted?: () => void; projectId?: string;
  actionPresentation?: "cards" | "list";
  onActionProcessed?: (action: ActionView) => void;
  loadedTasks?: readonly LoadedTask[];
  hideSourceSnippets?: boolean;
}) {
  // Group the request error with a sole failed card; multi-agent errors have no run attribution.
  const singleRun = view.agentOrder.length === 1 ? view.agents[view.agentOrder[0]] : undefined;
  const errorAgentRunId = view.error && singleRun?.status === "FAILED" ? singleRun.agentRunId : undefined;
  return <div className={styles.result} aria-busy={pending}>
    <AgentPanel view={view} projectId={projectId} loadedTasks={loadedTasks}
      errorAgentRunId={errorAgentRunId} onRetry={onRetry} pending={pending} />
    {pending && !view.agentOrder.length && <p role="status">Submitting request...</p>}
    <AnswerView view={view} hideSourceSnippets={hideSourceSnippets} />
    {view.error && !errorAgentRunId && <div className={styles.error} role="alert">
      <AiFailure {...view.error} projectId={projectId} />
      {onRetry && <Button size="small" icon={<ReloadOutlined />} disabled={pending} onClick={onRetry}>Retry</Button>}
    </div>}
    {view.status === "PARTIAL" && <p role="status">Some information is unavailable. Available results are shown.</p>}
    {Boolean(view.actionMessages?.length) && <section aria-label="Action history">
      <h3>Task action history</h3>{view.actionMessages!.map((text, index) => <p key={index}>{text}</p>)}
    </section>}
    {view.actions.length > 0 && <section aria-label="Pending actions" className={styles.actions}>
      <h3>Task actions</h3>
      {actionPresentation === "list"
        ? <TaskProposalList key={view.requestId ?? "current"} proposals={view.actions}
            pending={pending} projectId={projectId} onExecuted={onExecuted} onActionProcessed={onActionProcessed} />
        : view.actions.map((proposal) => <ConfirmCard key={proposal.actionId} proposal={proposal} projectId={projectId} onExecuted={onExecuted} />)}
    </section>}
  </div>;
}
