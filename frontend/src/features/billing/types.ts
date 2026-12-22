import type { Workspace, WorkspaceMember } from "../../api/workspaceApi";
import type { Project } from "../../api/projectApi";
import type { TokenUsage, UsageBreakdownView, UsageSummaryView, UsageTimeseriesView, RunStatus } from "../agent-system/types";

/** P1/P5 contracts, section 3.3/3.4; monetary estimates are deliberately never presented. */
export interface MemberUsage {
  userId: string; used: number; held: number; cap: number | null;
  capSource: "MEMBER" | "DEFAULT" | null; available: number | null;
}
export interface BillingOverview {
  planName: string; unit: "token";
  period: { key: string; start: string; nextResetAt: string; timezone: string };
  workspace: { limit: number; used: number; held: number; available: number };
  me: Omit<MemberUsage, "userId">; defaultMemberCap: number | null; policyVersion: string;
}
export interface UsageQuery {
  start: string; end: string; workspaceId: string; tz: string;
  scope: "me" | "workspace"; projectId?: string;
}
export interface UsageRequest {
  // The team's request-history sample includes records with unavailable preview and terminal metadata.
  requestId: string; startedAt: string; messagePreview: string | null; mode: string; status: RunStatus | null;
  terminationReason: string | null; tokens: TokenUsage; metered: boolean;
}
export interface UsageRequests {
  start: string; end: string; page: number; size: number; total: number; items: UsageRequest[];
}
export interface MemberCapUpdate {
  userId: string; cap: number | null; capSource: MemberUsage["capSource"];
}
export interface DefaultCapUpdate { cap: number | null }
export interface BillingClient {
  workspaces(): Promise<Workspace[]>;
  projects(workspaceId: string): Promise<Project[]>;
  adminAccess(workspaceId: string): Promise<boolean>;
  currentUserId(): Promise<string>;
  overview(workspaceId: string): Promise<BillingOverview>;
  members(workspaceId: string): Promise<{ periodKey: string; items: MemberUsage[] }>;
  people(workspaceId: string): Promise<WorkspaceMember[]>;
  setCap(workspaceId: string, userId: string, cap: number | null): Promise<MemberCapUpdate>;
  setDefault(workspaceId: string, cap: number | null): Promise<DefaultCapUpdate>;
  summary(query: UsageQuery): Promise<UsageSummaryView>;
  timeseries(query: UsageQuery): Promise<UsageTimeseriesView>;
  breakdown(query: UsageQuery, group: "agent" | "model"): Promise<UsageBreakdownView>;
  requests(query: UsageQuery, page: number, size: number): Promise<UsageRequests>;
}
