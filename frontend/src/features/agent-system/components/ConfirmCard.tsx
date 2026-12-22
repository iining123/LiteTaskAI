/**
 * A write proposal executes only through the backend confirmation endpoint.
 * Keep execution state on the card so subsequent stream events cannot re-enable it.
 * English calendar display preserves ISO date-only values for confirmation.
 * Explicit rejection uses solid danger styling without changing submission guards.
 */
import { useEffect, useRef, useState } from "react";
import { Button, DatePicker, Input, Select } from "antd";
import dayjs from "dayjs";
import { CheckOutlined, CloseOutlined } from "@ant-design/icons";
import { listProjectMembers } from "../../../api/projectApi";
import { AiRequestError, confirmAction, rejectAction } from "../api";
import type { ActionProposal, ActionView } from "../types";
import styles from "../AgentSystem.module.css";

interface Props {
  proposal: ActionProposal;
  projectId?: string;
  onExecuted?: () => void;
  onProcessed?: (action: ActionView, editedArgs: Record<string, unknown>) => void;
  onBusyChange?: (busy: boolean) => void;
  embedded?: boolean;
}
const labels: Record<string, string> = {
  title: "Task title", description: "Description", priority: "Priority", assigneeIds: "Assignees",
  dueDate: "Due Date", content: "Comment", stateName: "Status", assigneeNames: "Assignees",
};
const statuses: Record<ActionView["status"], string> = {
  PROPOSED: "Awaiting confirmation", EXECUTING: "Executing", EXECUTED: "Executed",
  FAILED: "Execution failed", REJECTED: "Rejected", EXPIRED: "Expired", WITHDRAWN: "Withdrawn",
};
function display(value: unknown) {
  return typeof value === "string" ? value : value === undefined ? "" : JSON.stringify(value, null, 2);
}

export default function ConfirmCard({ proposal, projectId, onExecuted, onProcessed, onBusyChange, embedded }: Props) {
  const [draft, setDraft] = useState<Record<string, string>>({});
  const [result, setResult] = useState<ActionView | undefined>(() =>
    proposal.status && proposal.status !== "PROPOSED"
      ? { actionId: proposal.actionId, toolId: proposal.toolId, summary: proposal.summary,
          status: proposal.status, result: proposal.result, errorMessage: proposal.errorMessage } : undefined);
  const [error, setError] = useState("");
  const [busy, setBusy] = useState(false);
  const [expired, setExpired] = useState(() => Date.parse(proposal.expiresAt) <= Date.now());
  const [processed, setProcessed] = useState(false);
  const [members, setMembers] = useState<{ value: string; label: string }[]>([]);
  const [memberError, setMemberError] = useState("");
  const [memberRevision, setMemberRevision] = useState(0);
  const lock = useRef(false);
  useEffect(() => {
    const timer = window.setInterval(() => setExpired(Date.parse(proposal.expiresAt) <= Date.now()), 1000);
    return () => window.clearInterval(timer);
  }, [proposal.expiresAt]);
  useEffect(() => {
    if (!projectId || !proposal.editableFields.includes("assigneeIds")) return;
    let active = true;
    setMemberError("");
    void listProjectMembers(projectId).then((page) => {
      if (active) setMembers(page.items.map((member) => ({ value: member.userId, label: member.displayName || member.email || member.userId })));
    }).catch(() => { if (active) setMemberError("Failed to load assignees."); });
    return () => { active = false; };
  }, [projectId, proposal.editableFields, memberRevision]);
  const disabled = busy || processed || expired || Boolean(result && result.status !== "PROPOSED");

  async function submit(operation: "confirm" | "reject") {
    if (lock.current || disabled) return;
    lock.current = true;
    setBusy(true);
    onBusyChange?.(true);
    setError("");
    try {
      const editedArgs: Record<string, unknown> = {};
      for (const field of operation === "confirm" ? proposal.editableFields : []) {
        if (!(field in draft)) continue;
        const original = proposal.args[field];
        const value = draft[field];
        if (field === "title" && !value.trim()) throw new Error("Task title cannot be empty.");
        if (field === "dueDate" && !value) throw new Error("Please enter a due date.");
        editedArgs[field] = field === "assigneeIds" || Array.isArray(original) || (original !== null && typeof original === "object")
          ? JSON.parse(value) : typeof original === "number" ? Number(value) : typeof original === "boolean" ? value === "true" : value;
      }
      const action = operation === "confirm"
        ? await confirmAction(proposal.actionId, Object.keys(editedArgs).length ? editedArgs : undefined)
        : await rejectAction(proposal.actionId);
      setResult(action);
      if (action.status === "FAILED") setError(action.errorMessage || "Failed to execute the action.");
      if (action.status === "EXECUTED") onExecuted?.();
      onProcessed?.(action, editedArgs);
    } catch (failure) {
      if (failure instanceof AiRequestError && failure.code === 40905) setProcessed(true);
      if (failure instanceof AiRequestError && failure.code === 41001) setExpired(true);
      setError(failure instanceof Error ? failure.message : "Action failed.");
    } finally {
      lock.current = false;
      setBusy(false);
      onBusyChange?.(false);
    }
  }

  const fields = [...new Set([...Object.keys(proposal.args), ...proposal.editableFields])];
  return <article className={embedded ? styles.confirmBody : styles.confirm} aria-label={proposal.summary}>
    <strong>{proposal.summary}</strong>
    <div className={styles.fields}>{fields.map((field) => {
      const value = draft[field] ?? display(proposal.args[field]);
      const editable = proposal.editableFields.includes(field);
      return <div className={styles.field} key={field}>
        <label htmlFor={`${proposal.actionId}-${field}`}>{labels[field] ?? field}</label>
        {!editable ? <span className={styles.fieldValue}>{value || "Not set"}</span>
          : field === "priority" ? <Select id={`${proposal.actionId}-${field}`} disabled={disabled} value={value || undefined}
              options={["URGENT", "HIGH", "MEDIUM", "LOW"].map((level) => ({ value: level, label: ({ URGENT: "Urgent", HIGH: "High", MEDIUM: "Medium", LOW: "Low" })[level] }))}
              onChange={(next) => setDraft((current) => ({ ...current, [field]: next }))} />
          : field === "assigneeIds" ? <Select id={`${proposal.actionId}-${field}`} mode="multiple" disabled={disabled || Boolean(memberError)}
              value={JSON.parse(value || "[]") as string[]} optionFilterProp="label"
              options={[...members, ...(Array.isArray(proposal.args[field]) ? (proposal.args[field] as string[]).filter((id) => !members.some((member) => member.value === id)).map((id) => ({ value: id, label: id })) : [])]}
              onChange={(next) => setDraft((current) => ({ ...current, [field]: JSON.stringify(next) }))} />
          : field === "dueDate" ? <DatePicker id={`${proposal.actionId}-${field}`} disabled={disabled}
              format="DD MMM YYYY" placeholder="Select date" value={value ? dayjs(value).locale("en") : null}
              onChange={(date) => setDraft((current) => ({ ...current, [field]: date ? date.format("YYYY-MM-DD") : "" }))} />
          : <Input.TextArea id={`${proposal.actionId}-${field}`} disabled={disabled} value={value}
              autoSize={{ minRows: 1, maxRows: 5 }} maxLength={field === "title" ? 255 : 10000}
              onChange={(event) => setDraft((current) => ({ ...current, [field]: event.target.value }))} />}
      </div>;
    })}</div>
    {memberError && <p role="alert">{memberError} <Button size="small" onClick={() => setMemberRevision((value) => value + 1)}>Retry</Button></p>}
    {error && <p className={styles.error} role="alert">{error}</p>}
    {result ? <div role="status">
      <strong className={result.status === "EXECUTED" ? styles.success : undefined}>{statuses[result.status]}</strong>
      {result.status === "EXECUTED" && typeof result.result?.id === "string" && projectId &&
        <p><a href={`/projects/${encodeURIComponent(projectId)}/board?issue=${encodeURIComponent(result.result.id)}`}>Open created task</a></p>}
      {result.result && <details><summary>Execution result</summary><pre className={styles.json}>{JSON.stringify(result.result, null, 2)}</pre></details>}
    </div> : processed ? <p role="status">This action has already been processed.</p> : expired ? <p role="status">This action has expired.</p> : <div className={styles.buttons}>
      <Button aria-label="Execute" type="primary" icon={<CheckOutlined />} disabled={disabled} loading={busy} onClick={() => void submit("confirm")}>Execute</Button>
      <Button aria-label="Reject" type="primary" danger icon={<CloseOutlined />} disabled={disabled} onClick={() => void submit("reject")}>Reject</Button>
    </div>}
  </article>;
}
