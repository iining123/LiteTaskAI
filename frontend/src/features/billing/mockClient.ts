import dayjs from "dayjs";
import { BillingApiError } from "./api";
import { todayIn, tokenTotal } from "./model";
import type { BillingClient, BillingOverview, UsageQuery, UsageRequest } from "./types";
import type { TokenUsage } from "../agent-system/types";

export const MOCK_WORKSPACE = "11111111-1111-4111-8111-111111111111";
export const MOCK_PROJECT = "22222222-2222-4222-8222-222222222222";
export type MockScenario = "normal" | "overdrawn" | "no-cap" | "empty" | "unavailable";
export type MockRole = "MEMBER" | "ADMIN" | "OWNER";
const tz = "Australia/Sydney";
const zero = (): TokenUsage => ({ inputCacheHit: 0, inputCacheMiss: 0, output: 0, reasoning: 0 });

/** Explicit dev/test injection only. The live route never imports this client or falls back to it. */
export function createBillingMock(role: MockRole = "ADMIN", scenario: MockScenario = "normal"): BillingClient {
  const today = todayIn(tz);
  let defaultCap: number | null = scenario === "no-cap" ? null : 100000;
  const people = [
    { id: "owner-membership", userId: "33333333-3333-4333-8333-333333333333", displayName: "Alex Morgan", email: "alex@almond.example", role: "OWNER", used: 132400 },
    { id: "admin-membership", userId: "44444444-4444-4444-8444-444444444444", displayName: "Sam Chen", email: "sam@almond.example", role: "ADMIN", used: 86400 },
    { id: "member-membership", userId: "55555555-5555-4555-8555-555555555555", displayName: "Jordan Lee", email: "jordan@almond.example", role: "MEMBER", used: 67500 },
    { id: "inactive-membership", userId: "66666666-6666-4666-8666-666666666666", displayName: "Riley Patel", email: "riley@almond.example", role: "MEMBER", used: 0 },
  ];
  const currentUser = people.find(person => person.role === role)!;
  const caps = new Map<string, number>();
  if (scenario !== "no-cap") caps.set(people[1].userId, 150000);
  const records = Array.from({ length: scenario === "empty" ? 0 : 45 }, (_, index) => ({
    project: index % 2 === 0 ? MOCK_PROJECT : "77777777-7777-4777-8777-777777777777",
    item: { requestId: `88888888-8888-4888-8888-${String(index + 1).padStart(12, "0")}`,
      startedAt: dayjs.tz(`${dayjs(today).subtract(Math.floor(index / 8), "day").format("YYYY-MM-DD")}T10:00:00`, tz).add(index % 8, "minute").toISOString(),
      messagePreview: ["What are the delivery risks for the next milestone?", "Summarize the API integration decisions.", "Break down the authentication rollout into tasks."][index % 3],
      mode: ["RISK", "KNOWLEDGE", "PLANNING"][index % 3], status: index % 5 === 2 ? "FAILED" : index % 5 === 3 ? "PARTIAL" : index % 5 === 4 ? "CANCELLED" : "SUCCEEDED",
      terminationReason: index % 5 === 2 ? "REQUEST_FAILED" : index % 5 === 4 ? "USER_CANCELLED" : "ANSWER_SAVED",
      tokens: { inputCacheHit: 100, inputCacheMiss: 400, output: 250, reasoning: 0 }, metered: index % 3 !== 1 } as UsageRequest,
  })).sort((a, b) => b.item.startedAt.localeCompare(a.item.startedAt));
  const selected = (query: UsageQuery) => records.filter(record => {
    const day = dayjs(record.item.startedAt).tz(tz).format("YYYY-MM-DD");
    return day >= query.start && day <= query.end && (!query.projectId || query.projectId === record.project);
  }).map(record => record.item);
  const sum = (items: UsageRequest[]) => items.reduce((total, item) => ({ inputCacheHit: total.inputCacheHit + item.tokens.inputCacheHit,
    inputCacheMiss: total.inputCacheMiss + item.tokens.inputCacheMiss, output: total.output + item.tokens.output, reasoning: total.reasoning + item.tokens.reasoning }), zero());
  const member = (person: typeof people[number]) => {
    const cap = caps.get(person.userId) ?? defaultCap;
    const used = scenario === "empty" ? 0 : person.used;
    return { userId: person.userId, used, held: 0, cap, capSource: caps.has(person.userId) ? "MEMBER" as const : defaultCap === null ? null : "DEFAULT" as const, available: cap === null ? null : cap - used };
  };
  const checkAdmin = () => { if (role === "MEMBER") throw new BillingApiError("Only administrators can operate", 40302, "mock-admin-trace", 403); };
  return {
    async workspaces() { return [{ id: MOCK_WORKSPACE, name: "Almond Workspace", currentUserRole: role }]; },
    async projects() { return [MOCK_PROJECT, "77777777-7777-4777-8777-777777777777"].map((id, i) => ({ id, workspaceId: MOCK_WORKSPACE, name: i ? "API Integration" : "Demo Release", identifier: `DEMO${i}`, status: "ACTIVE" })); },
    async adminAccess() { return role !== "MEMBER"; },
    async currentUserId() { return currentUser.userId; },
    async overview() {
      if (scenario === "unavailable") throw new BillingApiError("Workspace balance is temporarily unavailable.", 50301, "mock-overview-0138", 503);
      const start = dayjs(today).date(1).format("YYYY-MM-DD");
      const used = scenario === "overdrawn" ? 2012500 : scenario === "empty" ? 0 : 352200;
      const me = member(currentUser);
      return { planName: "Pro", unit: "token", period: { key: start, start: dayjs.tz(`${start}T00:00:00`, tz).format(), nextResetAt: dayjs.tz(`${dayjs(start).add(1, "month").format("YYYY-MM-DD")}T00:00:00`, tz).format(), timezone: tz },
        workspace: { limit: 2000000, used, held: scenario === "empty" ? 0 : 4000, available: 2000000 - used - (scenario === "empty" ? 0 : 4000) },
        me: { used: me.used, held: me.held, cap: me.cap, capSource: me.capSource, available: me.available }, defaultMemberCap: defaultCap, policyVersion: "mock-v1" } satisfies BillingOverview;
    },
    async members() { checkAdmin(); return { periodKey: dayjs(today).date(1).format("YYYY-MM-DD"), items: people.filter(person => person.used > 0 || caps.has(person.userId)).map(member) }; },
    async people() { checkAdmin(); return people.map(person => ({ id: person.id, userId: person.userId, displayName: person.displayName, email: person.email, role: person.role, workspaceId: MOCK_WORKSPACE })); },
    async setCap(_id, userId, cap) { checkAdmin(); if (role === "ADMIN" && userId === people[0].userId) throw new BillingApiError("Administrators cannot change the owner's limit", 40304, "mock-owner", 403); if (cap === null) caps.delete(userId); else caps.set(userId, cap); return { userId, cap, capSource: cap === null ? "DEFAULT" : "MEMBER" }; },
    async setDefault(_id, cap) { checkAdmin(); defaultCap = cap; return { cap }; },
    async summary(query) { const items = selected(query); return { start: query.start, end: query.end, requests: items.length, modelCalls: items.length, toolCalls: items.length, tokens: sum(items), estimatedCost: null, currency: "USD" }; },
    async timeseries(query) {
      const points = [];
      for (let date = dayjs(query.start); date.format("YYYY-MM-DD") <= query.end; date = date.add(1, "day")) {
        const day = date.format("YYYY-MM-DD"); const items = selected(query).filter(item => dayjs(item.startedAt).tz(tz).format("YYYY-MM-DD") === day);
        points.push({ day, requests: items.length, tokens: sum(items), estimatedCost: null });
      }
      return { start: query.start, end: query.end, points };
    },
    async breakdown(query, groupBy) { checkAdmin(); const items = selected(query); return { start: query.start, end: query.end, groupBy, items: items.length ? [{ key: groupBy === "agent" ? "progress" : "preview-model", requests: items.length * 3, calls: items.length * 3, tokens: { ...zero(), output: tokenTotal(sum(items)) * 3 }, estimatedCost: null }] : [] }; },
    async requests(query, page, size) { const items = selected(query); return { start: query.start, end: query.end, page, size, total: items.length, items: items.slice((page - 1) * size, page * size) }; },
  };
}
