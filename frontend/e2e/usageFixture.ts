import dayjs from "dayjs";
import type { TokenUsage, UsageBreakdownItem, UsageBreakdownView, UsageSummaryView, UsageTimeseriesView } from "../src/features/agent-system/types";

type UsageRecord = {
  day: string;
  projectId: string;
  agent: string;
  model: string;
  requests: number;
  tokens: TokenUsage;
  costUnits: number;
};
const emptyTokens = (): TokenUsage => ({ inputCacheHit: 0, inputCacheMiss: 0, output: 0, reasoning: 0 });
function sumTokens(records: UsageRecord[]): TokenUsage {
  return records.reduce((total, record) => ({
    inputCacheHit: total.inputCacheHit + record.tokens.inputCacheHit,
    inputCacheMiss: total.inputCacheMiss + record.tokens.inputCacheMiss,
    output: total.output + record.tokens.output,
    reasoning: total.reasoning + record.tokens.reasoning,
  }), emptyTokens());
}
const sumRequests = (records: UsageRecord[]) => records.reduce((total, record) => total + record.requests, 0);
// Integer cost units keep all three synthetic responses consistent without real pricing.
const sumCost = (records: UsageRecord[]) => records.reduce((total, record) => total + record.costUnits, 0) / 10000;

/** Preview-only records for the last 30 local days; model names/prices are fictional. */
export function createUsageFixture(projectIds: string[], today = dayjs().format("YYYY-MM-DD")) {
  const records: UsageRecord[] = [];
  for (let offset = 29; offset >= 0; offset--) {
    projectIds.forEach((projectId, projectIndex) => {
      ["risk", "progress", "knowledge", "planning"].forEach((agent, agentIndex) => {
        const requests = (offset % 3 + 1) * (agentIndex + 1) * (projectIndex + 1);
        records.push({
          day: dayjs(today).subtract(offset, "day").format("YYYY-MM-DD"), projectId, agent,
          model: agentIndex % 2 === 0 ? "mock-model-a" : "mock-model-b", requests,
          tokens: { inputCacheHit: requests * 100, inputCacheMiss: requests * 400, output: requests * 150, reasoning: requests * 50 },
          costUnits: requests * (agentIndex + 1),
        });
      });
    });
  }
  return (parameters: URLSearchParams): { summary: UsageSummaryView; timeseries: UsageTimeseriesView; breakdown: UsageBreakdownView } => {
    const start = parameters.get("start") ?? "";
    const end = parameters.get("end") ?? "";
    const projectId = parameters.get("project_id");
    const groupBy = parameters.get("group_by") === "model" ? "model" : "agent";
    const selected = records.filter((record) => record.day >= start && record.day <= end && (!projectId || record.projectId === projectId));
    const requests = sumRequests(selected);
    const summary: UsageSummaryView = { start, end, requests, modelCalls: requests, toolCalls: requests * 2, tokens: sumTokens(selected), estimatedCost: sumCost(selected), currency: "USD" };
    const days = [...new Set(selected.map((record) => record.day))];
    const timeseries: UsageTimeseriesView = { start, end, points: days.map((day) => {
      const daily = selected.filter((record) => record.day === day);
      return { day, requests: sumRequests(daily), tokens: sumTokens(daily), estimatedCost: sumCost(daily) };
    }) };
    const keys = [...new Set(selected.map((record) => record[groupBy]))];
    const items: UsageBreakdownItem[] = keys.map((key) => {
      const grouped = selected.filter((record) => record[groupBy] === key);
      return { key, requests: sumRequests(grouped), calls: sumRequests(grouped), tokens: sumTokens(grouped), estimatedCost: sumCost(grouped) };
    });
    return { summary, timeseries, breakdown: { start, end, groupBy, items } };
  };
}
