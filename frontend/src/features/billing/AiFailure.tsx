import { useEffect, useState } from "react";
import { getProjectDetail } from "../../api/projectApi";
import { billingClient } from "./api";
import { zoned } from "./model";
import { TraceId } from "./ErrorNotice";

/** Only quota exhaustion needs another lookup; never infer a reset schedule in the browser. */
export default function AiFailure({ message, code, traceId, projectId }: { message: string; code?: number; traceId?: string; projectId?: string }) {
  const [reset, setReset] = useState<{ projectId: string; text: string }>();
  useEffect(() => {
    let active = true;
    if (code === 40201 && projectId) {
      void getProjectDetail(projectId).then(project => billingClient.overview(project.workspaceId)).then(overview => {
        if (active) setReset({ projectId, text: ` Resets on ${zoned(overview.period.nextResetAt, overview.period.timezone, "D MMM YYYY [at] HH:mm")} (${overview.period.timezone}).` });
      }).catch(() => undefined);
    }
    return () => { active = false; };
  }, [code, projectId]);
  const text = code === 40201 ? `Your workspace quota has been reached.${reset && reset.projectId === projectId ? reset.text : " Check AI Usage for the next reset."}`
    : code === 40203 ? "Your individual token limit has been reached. Please contact a workspace administrator."
      : code === 42902 ? "Your workspace has too many AI requests in progress. Please try again shortly." : message;
  return <div><span>{text}</span>{code && [40201, 40203, 42902].includes(code) && <small> (Error {code})</small>}<TraceId traceId={traceId} /></div>;
}
