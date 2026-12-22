/** One card per Agent; concurrent updates come from real events, never fabricated progress. */

import type { RequestView } from "../state";
import type { LoadedTask } from "../renderers/registry";
import AgentCard from "./AgentCard";
import styles from "../AgentSystem.module.css";

interface Props {
  view: RequestView;
  projectId?: string;
  loadedTasks?: readonly LoadedTask[];
  errorAgentRunId?: string;
  onRetry?: () => void;
  pending?: boolean;
}

export default function AgentPanel({ view, projectId, loadedTasks, errorAgentRunId, onRetry, pending }: Props) {
  if (view.agentOrder.length === 0) return null;
  return (
    <section aria-label="Agent analysis" className={styles.panel}>
      {view.agentOrder.map((id) => {
        const run = view.agents[id];
        // Sources enrich navigation only; task names still use task data.
        return run ? <AgentCard key={id} run={run} projectId={projectId} loadedTasks={loadedTasks} citations={view.citations}
          errorMessage={errorAgentRunId === id ? view.error?.message : undefined}
          errorCode={errorAgentRunId === id ? view.error?.code : undefined}
          traceId={errorAgentRunId === id ? view.error?.traceId : undefined}
          onRetry={errorAgentRunId === id ? onRetry : undefined} pending={pending} /> : null;
      })}
      {view.synthesizing && <div role="status">Combining results...</div>}
    </section>
  );
}
