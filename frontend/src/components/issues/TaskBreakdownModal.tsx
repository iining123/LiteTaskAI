/* eslint-disable react-refresh/only-export-components -- pure helpers are exported for unit tests */
import { useEffect, useState } from "react";
import { Button, Input, InputNumber, Modal } from "antd";
import { RobotOutlined } from "@ant-design/icons";
import { getIssueDetail } from "../../api/issueApi";
import { useAiRequest } from "../../features/agent-system/useAiRequest";
import AiResult from "../../features/agent-system/components/AiResult";
import type { ActionView } from "../../features/agent-system/types";
import styles from "./TaskBreakdownModal.module.css";

type Props = {
  issueId?: string | null;
  projectId?: string;
  open: boolean;
  onClose: () => void;
  onExecuted?: () => void;
};

/** Retained for callers that use the project's existing priority labels. */
export function priorityLabel(priority?: string) {
  return ({ URGENT: "Urgent", HIGH: "High", LOW: "Low" })[priority ?? ""] ?? "Medium";
}

/** Both task-breakdown entries reuse the project suggestion list and review dialogs. */
export default function TaskBreakdownModal({ issueId, projectId, open, onClose, onExecuted }: Props) {
  const [hint, setHint] = useState("");
  const [count, setCount] = useState<number | null>(5);
  const [resolvedProject, setResolvedProject] = useState<string>();
  const [error, setError] = useState("");
  const [actionStatuses, setActionStatuses] = useState<Record<string, ActionView["status"]>>({});
  const [closeWarningOpen, setCloseWarningOpen] = useState(false);
  const [pendingActionCount, setPendingActionCount] = useState(0);
  const ai = useAiRequest(`${open}:${issueId ?? ""}`);
  useEffect(() => {
    let active = true;
    setHint("");
    setCount(5);
    setError("");
    setActionStatuses({});
    setCloseWarningOpen(false);
    setPendingActionCount(0);
    setResolvedProject(projectId);
    if (open && issueId && !projectId) {
      void getIssueDetail(issueId).then((detail) => { if (active) setResolvedProject(detail.projectId); })
        .catch((failure) => { if (active) setError(failure instanceof Error ? failure.message : "Failed to load projects."); });
    }
    return () => { active = false; };
  }, [issueId, projectId, open]);
  async function generate() {
    if (!issueId || !resolvedProject || ai.pending) return;
    setActionStatuses({});
    setCloseWarningOpen(false);
    setPendingActionCount(0);
    await ai.start({ projectId: resolvedProject, taskId: issueId, agentId: "planning",
      message: `Break down this task into at most ${count ?? 5} actionable sub-tasks and propose creation actions for confirmation.\n${hint.trim()}` });
  }
  function dismiss() {
    if (ai.pending) return;
    setCloseWarningOpen(false);
    setPendingActionCount(0);
    setActionStatuses({});
    // Discard only the local view; pending backend actions are not rejected or executed.
    ai.reset();
    onClose();
  }
  function requestClose() {
    if (ai.pending) return;
    // Check expiry at close time and use the action status returned by review decisions.
    const now = Date.now();
    const remaining = ai.view.actions.filter((proposal) => {
      const status = actionStatuses[proposal.actionId] ?? "PROPOSED";
      return (status === "PROPOSED" || status === "EXECUTING") && Date.parse(proposal.expiresAt) > now;
    }).length;
    setPendingActionCount(remaining);
    if (remaining > 0) setCloseWarningOpen(true);
    else dismiss();
  }
  return <><Modal title={<span><RobotOutlined /> AI Task Breakdown</span>} open={open} footer={null} width={720} zIndex={1100}
    onCancel={requestClose} closable={!ai.pending} mask={{ closable: !ai.pending }} keyboard={!ai.pending}>
    <div className={styles.form}>
      <label>Hint optional<Input.TextArea aria-label="Hint optional" value={hint} maxLength={3500} rows={3} disabled={ai.pending}
        placeholder="Focus on frontend implementation, backend API, testing..." onChange={(event) => setHint(event.target.value)} /></label>
      <label>Max tasks<InputNumber aria-label="Max tasks" min={1} max={20} value={count} disabled={ai.pending} onChange={setCount} /></label>
      <Button type="primary" icon={<RobotOutlined />} loading={ai.pending} disabled={!resolvedProject || !issueId || ai.pending}
        onClick={() => void generate()}>Generate Breakdown</Button>
    </div>
    {error && <p role="alert">{error}</p>}
    {ai.view.status === "IDLE" ? <p>No breakdown suggestions yet.</p> : <AiResult view={ai.view} pending={ai.pending} projectId={resolvedProject} actionPresentation="list"
      onRetry={ai.canRetry ? () => void ai.retry() : undefined} onExecuted={onExecuted}
      onActionProcessed={(action) => setActionStatuses((current) => ({ ...current, [action.actionId]: action.status }))} />}
  </Modal>
  {/* Match project warnings while keeping Escape/close as a return to review. */}
  <Modal title="Unreviewed task suggestions" open={open && closeWarningOpen} centered zIndex={1400}
    onCancel={() => setCloseWarningOpen(false)}
    footer={[
      <Button key="review" type="primary" onClick={() => setCloseWarningOpen(false)}>Keep reviewing</Button>,
      <Button key="close" type="primary" danger disabled={ai.pending} onClick={dismiss}>Close anyway</Button>,
    ]}>
    <p>{pendingActionCount} task suggestion{pendingActionCount === 1 ? "" : "s"} still {pendingActionCount === 1 ? "needs" : "need"} an Execute or Reject decision.</p>
    <p>Closing does not execute or reject these actions.</p>
  </Modal></>;
}
