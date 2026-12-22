import { useState } from "react";
import { CopyOutlined, CheckOutlined } from "@ant-design/icons";
import { BillingApiError } from "./api";

/** Never replace missing/failed data with zero; retain the backend trace for support. */
export function TraceId({ traceId }: { traceId?: string }) {
  const [copied, setCopied] = useState(false);
  const [failed, setFailed] = useState(false);
  if (!traceId) return null;
  return <div style={{ fontSize: 12, overflowWrap: "anywhere", marginTop: 8 }}>
    Trace ID: <code>{traceId}</code>{" "}<button type="button" aria-label="Copy trace ID" title="Copy trace ID"
      style={{ cursor: "pointer", border: 0, background: "transparent", color: "inherit" }} onClick={() => {
        void navigator.clipboard.writeText(traceId).then(() => { setCopied(true); setFailed(false); }).catch(() => setFailed(true));
      }}>{copied ? <CheckOutlined /> : <CopyOutlined />}</button>
    {copied && <span role="status">Copied</span>}{failed && <span role="status">Copy unavailable. Select the trace ID to copy it.</span>}
  </div>;
}
export default function ErrorNotice({ error, retry }: { error: unknown; retry?: () => void }) {
  const messages: Record<number, string> = { 40302: "Only workspace administrators can perform this action.",
    40303: "You do not have access to this workspace.", 40304: "The owner's usage cannot be limited." };
  const apiError = error instanceof BillingApiError ? error : undefined;
  return <div role="alert" style={{ color: "#b42332", padding: "12px 0" }}>
    <span>{(apiError?.code && messages[apiError.code]) || (error instanceof Error ? error.message : "Unable to load data. Please try again.")}</span>
    {apiError?.code && <small> (Error {apiError.code})</small>}
    <TraceId traceId={apiError?.traceId} />{retry && <button type="button" onClick={retry} style={{ cursor: "pointer", marginTop: 8 }}>Retry</button>}
  </div>;
}
