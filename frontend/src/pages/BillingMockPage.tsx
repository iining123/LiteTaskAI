import { useMemo, useState } from "react";
import UsageDashboard from "../features/billing/UsageDashboard";
import { createBillingMock, type MockRole, type MockScenario } from "../features/billing/mockClient";

/** Development-only review of the real page with contract-shaped, in-memory responses. */
export default function BillingMockPage() {
  const [role, setRole] = useState<MockRole>("ADMIN");
  const [scenario, setScenario] = useState<MockScenario>("normal");
  const client = useMemo(() => createBillingMock(role, scenario), [role, scenario]);
  return <div style={{ background: "#fff", minHeight: "100vh", color: "#253347" }}>
    <div style={{ display: "flex", padding: "15px 32px", gap: 16, flexWrap: "wrap", borderBottom: "1px solid #e7eaf0", fontSize: 12 }}>
      <strong>AI Usage / Preview</strong><label>View as <select aria-label="View as" style={{ cursor: "pointer" }} value={role} onChange={event => setRole(event.target.value as MockRole)}>
        <option value="MEMBER">Member</option><option value="ADMIN">Admin</option><option value="OWNER">Owner</option></select></label>
      <label>State <select aria-label="Preview state" style={{ cursor: "pointer" }} value={scenario} onChange={event => setScenario(event.target.value as MockScenario)}>
        <option value="normal">Normal</option><option value="overdrawn">Over quota</option><option value="no-cap">No individual limit</option><option value="empty">No activity</option><option value="unavailable">Service unavailable</option></select></label>
    </div><UsageDashboard key={`${role}-${scenario}`} client={client} />
  </div>;
}
