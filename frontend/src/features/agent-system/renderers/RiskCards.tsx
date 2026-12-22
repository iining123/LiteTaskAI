/** Risk-card renderer (risk_cards in agents.yaml); see backend schemas/agents/risk.json. */

import { useEffect, useMemo, useRef, useState } from "react";
import { getIssueDetail } from "../../../api/issueApi";
import type { LoadedTask, OutputRendererProps } from "./registry";
import CitationLink from "../components/CitationLink";
import styles from "../AgentSystem.module.css";

const EMPTY_TASKS: readonly LoadedTask[] = [];
const UUID_PATTERN = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;
type TaskScope = { status: "VALID"; title: string } | { status: "OUT_OF_SCOPE" | "UNAVAILABLE" };
const UNAVAILABLE_SCOPE: TaskScope = { status: "UNAVAILABLE" };

/** Task identity and project membership must be verified before rendering risk details. */
function checkTaskScope(task: LoadedTask | undefined, taskId: string, projectId: string): TaskScope {
  if (!task || task.id !== taskId || typeof task.projectId !== "string" || !UUID_PATTERN.test(task.projectId)) {
    return UNAVAILABLE_SCOPE;
  }
  if (task.projectId !== projectId) return { status: "OUT_OF_SCOPE" };
  return { status: "VALID", title: typeof task.title === "string" ? task.title.trim() : "" };
}

export default function RiskCards({ output, projectId, loadedTasks = EMPTY_TASKS, citations }: OutputRendererProps) {
  const [queriedScopes, setQueriedScopes] = useState<Record<string, TaskScope | undefined>>({});
  // Reuse the existing detail read for scope and title, including cached failures.
  const lookups = useRef(new Map<string, Promise<TaskScope>>());
  const levels: Record<string, string> = { URGENT: "Urgent", HIGH: "High", MEDIUM: "Medium", LOW: "Low" };
  const sorted = useMemo(() => {
    const cards = Array.isArray(output.cards) ? output.cards : [];
    const order = ["URGENT", "HIGH", "MEDIUM", "LOW"];
    return cards.filter((card): card is Record<string, unknown> => Boolean(card && typeof card === "object"))
      .sort((a, b) => order.indexOf(String(a.level)) - order.indexOf(String(b.level)));
  }, [output]);
  // Known foreign tasks are excluded immediately without an additional detail request.
  const loadedScopes = useMemo(() => {
    if (!sorted.length || !projectId || !UUID_PATTERN.test(projectId)) return new Map<string, TaskScope>();
    const riskIds = new Set(sorted.map((card) => card.taskId)
      .filter((id): id is string => typeof id === "string" && UUID_PATTERN.test(id)));
    return new Map(loadedTasks
      .filter((task) => riskIds.has(task.id))
      .map((task) => [task.id, checkTaskScope(task, task.id, projectId)]));
  }, [loadedTasks, projectId, sorted]);

  useEffect(() => {
    if (!projectId || !UUID_PATTERN.test(projectId) || !sorted.length) return;
    let active = true;
    const taskIds = new Set(sorted.map((card) => card.taskId)
      .filter((id): id is string => typeof id === "string" && UUID_PATTERN.test(id) && !loadedScopes.has(id)));
    for (const taskId of taskIds) {
      const key = `${projectId}:${taskId}`;
      let lookup = lookups.current.get(key);
      if (!lookup) {
        lookup = getIssueDetail(taskId).then((task) => checkTaskScope(task, taskId, projectId))
          .catch(() => UNAVAILABLE_SCOPE);
        lookups.current.set(key, lookup);
      }
      void lookup.then((scope) => {
        if (active) setQueriedScopes((current) => current[key] === scope ? current : { ...current, [key]: scope });
      });
    }
    // A project switch or unmounted card must not receive stale query results.
    return () => { active = false; };
  }, [projectId, sorted, loadedScopes]);

  const checked = sorted.map((card) => {
    const taskId = typeof card.taskId === "string" ? card.taskId : "";
    const scope = projectId && UUID_PATTERN.test(projectId) && UUID_PATTERN.test(taskId)
      ? loadedScopes.get(taskId) ?? queriedScopes[`${projectId}:${taskId}`] : UNAVAILABLE_SCOPE;
    return { card, taskId, scope };
  });
  // Show only verified current-project risks; foreign cards are omitted silently.
  const visible = checked.filter((item) => item.scope?.status === "VALID");
  const checkingCount = checked.filter((item) => !item.scope).length;
  const unavailableCount = checked.filter((item) => item.scope?.status === "UNAVAILABLE").length;

  return <>
    {/* An incomplete check must not be presented as a definitive zero-risk result. */}
    <p>{checkingCount || unavailableCount ? "Verified risks" : "Risks found"}: {visible.length}</p>
    {checkingCount > 0 && <p role="status">Checking task scope...</p>}
    {unavailableCount > 0 && <p role="alert" className={styles.notice}>Unable to verify task scope. Risk results may be incomplete.</p>}
    <ul className={styles.risks}>{visible.map(({ card, taskId, scope }, index) => {
      const title = scope?.status === "VALID" ? scope.title : "";
      return <li key={`${taskId}:${index}`} data-risk-level={String(card.level)}>
        <div className={styles.riskHeader}>
          <strong className={styles.riskTaskName}>{title ? `Task: ${title}` : "Task"}</strong>
          <span className={styles.riskLevel}>{levels[String(card.level)] ?? String(card.level)} risk</span>
          <small className={styles.riskTaskId}>({taskId})</small>
        </div>
        {Array.isArray(card.reasons) && card.reasons.map((reason, i) => <p key={i}>{String(reason.detail ?? "")}</p>)}
        {typeof card.suggestion === "string" && <p>{card.suggestion}</p>}
        {/* Match the source ID, not its title or refId (comments have comment IDs). */}
        {Array.isArray(card.citationIds) && <p>{card.citationIds.map((id, i) =>
          <CitationLink key={`${String(id)}:${i}`} citation={citations?.find((source) => source.id === id)}>
            Citation {i + 1}{" "}
          </CitationLink>)}</p>}
      </li>;
    })}</ul>
    {Array.isArray(output.insufficient) && output.insufficient.map((item, i) => <p className={styles.notice} key={i}>{String(item)}</p>)}
  </>;
}
