import { useState } from "react";
import { Modal } from "antd";
import { RightOutlined } from "@ant-design/icons";
import type { ActionProposal, ActionView } from "../types";
import ConfirmCard from "./ConfirmCard";
import styles from "../AgentSystem.module.css";

interface Props {
  proposals: ActionProposal[];
  projectId?: string;
  pending?: boolean;
  onExecuted?: () => void;
  onActionProcessed?: (action: ActionView) => void;
}

const statusLabels: Record<ActionView["status"], string> = {
  PROPOSED: "Pending", EXECUTING: "Executing", EXECUTED: "Executed",
  FAILED: "Failed", REJECTED: "Rejected", EXPIRED: "Expired", WITHDRAWN: "Withdrawn",
};

/** Keep each proposal's review state when returning to the numbered list. */
function ProposalRow({ proposal, index, projectId, pending, onExecuted, onActionProcessed }: {
  proposal: ActionProposal; index: number;
} & Omit<Props, "proposals">) {
  const [open, setOpen] = useState(false);
  const [busy, setBusy] = useState(false);
  const [result, setResult] = useState<ActionView | undefined>(() =>
    proposal.status && proposal.status !== "PROPOSED"
      ? { actionId: proposal.actionId, toolId: proposal.toolId, summary: proposal.summary,
          status: proposal.status, result: proposal.result, errorMessage: proposal.errorMessage } : undefined);
  const [reviewedTitle, setReviewedTitle] = useState<string>();
  const title = reviewedTitle ?? String(result?.result?.title ?? proposal.args.title ?? proposal.summary);
  const status = result?.status ?? "PROPOSED";
  return <li>
    <button type="button" className={styles.proposalRow} disabled={pending}
      aria-label={`Suggestion ${index + 1}: ${title}`} onClick={() => setOpen(true)}>
      <span className={styles.proposalNumber} aria-hidden="true">{index + 1}</span>
      <span className={styles.proposalTitle}>{title}</span>
      <span className={styles.proposalStatus} data-status={status}>{statusLabels[status]}</span>
      <RightOutlined aria-hidden="true" />
    </button>
    {result?.status === "EXECUTED" && typeof result.result?.id === "string" && projectId &&
      <a href={`/projects/${encodeURIComponent(projectId)}/board?issue=${encodeURIComponent(result.result.id)}`}>Open created task</a>}
    <Modal title={`Suggestion ${index + 1}`} open={open} footer={null} width={620}
      zIndex={1300} centered destroyOnHidden={false}
      closable={!busy} keyboard={!busy} mask={{ closable: !busy }}
      onCancel={() => { if (!busy) setOpen(false); }}>
      <ConfirmCard proposal={proposal} projectId={projectId} onExecuted={onExecuted} embedded
        onBusyChange={setBusy} onProcessed={(action, editedArgs) => {
          setResult(action);
          onActionProcessed?.(action);
          if (action.status === "EXECUTED") {
            setReviewedTitle(String(action.result?.title ?? editedArgs.title ?? proposal.args.title ?? proposal.summary));
          }
          // Keep failures visible; completed decisions return to the suggestion list.
          if (action.status === "EXECUTED" || action.status === "REJECTED") setOpen(false);
        }} />
    </Modal>
  </li>;
}

export default function TaskProposalList({ proposals, ...props }: Props) {
  return <ol className={styles.proposalList} aria-label="Task suggestions">
    {proposals.map((proposal, index) => <ProposalRow key={proposal.actionId}
      proposal={proposal} index={index} {...props} />)}
  </ol>;
}
