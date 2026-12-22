import { API_BASE_URL } from "../../config/api";
import type { PageResult, Workspace, WorkspaceMember } from "../../api/workspaceApi";
import type { Project } from "../../api/projectApi";
import { getCurrentIdentity } from "../../api/userApi";
import type { BillingClient, UsageQuery } from "./types";
import { ContractValidationError, parseOverview, parseMembers, parseMemberCap, parseDefaultCap, parseSummary, parseTimeseries, parseBreakdown, parseRequests } from "./contracts";

export class BillingApiError extends Error {
  readonly code?: number;
  readonly traceId?: string;
  readonly status?: number;
  constructor(message: string, code?: number, traceId?: string, status?: number) {
    super(message); this.name = "BillingApiError";
    this.code = code; this.traceId = traceId; this.status = status;
  }
}

/** Gateway authentication only: never send trusted X-User-Id/X-Auth-Source headers from the browser. */
export async function billingHttp<T>(path: string, cap?: number | null, parse?: (value: unknown) => T): Promise<T> {
  const token = localStorage.getItem("accessToken");
  const response = await fetch(`${API_BASE_URL}${path}`, {
    method: cap === undefined ? "GET" : "PUT",
    headers: { Accept: "application/json", "X-Request-Id": crypto.randomUUID(),
      ...(token ? { Authorization: `Bearer ${token}` } : {}), ...(cap !== undefined ? { "Content-Type": "application/json" } : {}) },
    body: cap === undefined ? undefined : JSON.stringify({ cap }), signal: AbortSignal.timeout(10000),
  });
  const body = await response.json().catch(() => null);
  if (!response.ok || (body && typeof body.code === "number" && body.code !== 0)) {
    if (response.status === 401) {
      localStorage.removeItem("accessToken");
      if (window.location.pathname !== "/login") window.location.replace("/login");
    }
    throw new BillingApiError(body?.message || `Request failed (${response.status})`, body?.code,
      body?.traceId || response.headers.get("X-Trace-Id") || undefined, response.status);
  }
  if (body === null) throw new BillingApiError("The server returned an invalid response.", undefined, response.headers.get("X-Trace-Id") || undefined, response.status);
  // P1/P5 payloads are validated before any UI state can consume them; only core unwraps envelopes.
  if (parse) {
    try { return parse(body); }
    catch (error) {
      if (!(error instanceof ContractValidationError)) throw error;
      throw new BillingApiError(error.message, undefined, response.headers.get("X-Trace-Id") || undefined, response.status);
    }
  }
  return (typeof body.code === "number" ? body.data : body) as T;
}

async function allPages<T>(path: string): Promise<T[]> {
  const items: T[] = [];
  let page = 1;
  for (;;) {
    const result = await billingHttp<PageResult<T>>(`${path}?page=${page}&size=50`);
    items.push(...result.items);
    if (!result.hasNext) return items;
    page++;
  }
}
const billingPath = (id: string) => `/billing/workspaces/${encodeURIComponent(id)}`;
export function usageParams(query: UsageQuery) {
  const params = new URLSearchParams({ start: query.start, end: query.end, workspace_id: query.workspaceId, tz: query.tz, scope: query.scope });
  if (query.projectId) params.set("project_id", query.projectId);
  return params;
}
const usage = <T,>(endpoint: string, query: UsageQuery, parse: (value: unknown) => T, extras: Record<string, string> = {}) => {
  const params = usageParams(query);
  Object.entries(extras).forEach(([key, value]) => params.set(key, value));
  return billingHttp<T>(`/ai/usage/${endpoint}?${params}`, undefined, parse);
};

export const billingClient: BillingClient = {
  workspaces: () => allPages<Workspace>("/workspaces"),
  projects: id => allPages<Project>(`/workspaces/${encodeURIComponent(id)}/projects`),
  people: id => allPages<WorkspaceMember>(`/workspaces/${encodeURIComponent(id)}/members`),
  async adminAccess(id) {
    try { await billingHttp(`/workspaces/${encodeURIComponent(id)}/admin-access`); return true; }
    catch (error) { if (error instanceof BillingApiError && error.status === 403) return false; throw error; }
  },
  currentUserId: async () => (await getCurrentIdentity()).userId,
  overview: id => billingHttp(`${billingPath(id)}/overview`, undefined, parseOverview),
  members: id => billingHttp(`${billingPath(id)}/members`, undefined, parseMembers),
  setCap: (id, userId, cap) => billingHttp(`${billingPath(id)}/member-caps/${encodeURIComponent(userId)}`, cap, parseMemberCap),
  setDefault: (id, cap) => billingHttp(`${billingPath(id)}/member-caps/default`, cap, parseDefaultCap),
  summary: query => usage("summary", query, parseSummary),
  timeseries: query => usage("timeseries", query, parseTimeseries),
  breakdown: (query, group) => usage("breakdown", query, parseBreakdown, { group_by: group }),
  requests: (query, page, size) => usage("requests", { ...query, scope: "me" }, parseRequests, { page: String(page), size: String(size) }),
};
