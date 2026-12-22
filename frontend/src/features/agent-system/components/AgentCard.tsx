/* eslint-disable react-hooks/static-components -- registry returns stable, module-level component types */
import type { AgentRunView } from "../state";
import type { Citation } from "../types";
import type { LoadedTask } from "../renderers/registry";
import { getRenderer } from "../renderers/registry";
import { RobotOutlined, LoadingOutlined, ReloadOutlined } from "@ant-design/icons";
import { Button } from "antd";
import styles from "../AgentSystem.module.css";
import AiFailure from "../../billing/AiFailure";

interface Props {
  run: AgentRunView;
  projectId?: string;
  loadedTasks?: readonly LoadedTask[];
  citations?: readonly Citation[];
  errorMessage?: string;
  errorCode?: number;
  traceId?: string;
  onRetry?: () => void;
  pending?: boolean;
}

const STATUS_TEXT: Record<AgentRunView["status"], string> = {
  RUNNING: "Running",
  SUCCEEDED: "Completed",
  PARTIAL: "Partially completed",
  FAILED: "Failed",
  CANCELLED: "Cancelled",
};

export default function AgentCard({ run, projectId, loadedTasks, citations, errorMessage, errorCode, traceId, onRetry, pending = false }: Props) {
  const Renderer = getRenderer(run.renderer);
  return (
    <article className={styles.agent} data-agent={run.agentId} data-status={run.status}>
      <div className={styles.agentHeader}>
        <strong><RobotOutlined />{run.title}</strong>
        <span className={styles.status}>{run.status === "RUNNING" && <LoadingOutlined spin />} {STATUS_TEXT[run.status]}</span>
      </div>
      {run.currentStep && <div className={styles.step}>{run.currentStep}</div>}
      {run.latencyMs !== undefined && <small>{(run.latencyMs / 1000).toFixed(1)}s</small>}
      {run.status === "FAILED" && errorMessage && <div className={styles.agentError} role="alert">
        <AiFailure message={errorMessage} code={errorCode} traceId={traceId} projectId={projectId} />
        {onRetry && <Button size="small" icon={<ReloadOutlined />} disabled={pending} onClick={onRetry}>Retry</Button>}
      </div>}
      {/* Failed runs have no valid analysis, even if an upstream sends leftover output. */}
      {run.status !== "FAILED" && run.output && <details><summary>Analysis results</summary><Renderer output={run.output}
        projectId={projectId} loadedTasks={loadedTasks} citations={citations} /></details>}
    </article>
  );
}
