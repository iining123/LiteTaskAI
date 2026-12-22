import { describe, expect, it } from "vitest";
import { createUsageFixture } from "../../e2e/usageFixture";

// Validate preview aggregation separately from production UI/transport tests.
const usage = createUsageFixture(["project-a", "project-b"], "2026-10-13");
const query = (extra: Record<string, string> = {}) => new URLSearchParams({ start: "2026-10-07", end: "2026-10-13", ...extra });
describe("sample usage fixture", () => {
  it("keeps summary, daily points and Agent totals consistent", () => {
    const { summary, timeseries, breakdown } = usage(query());
    expect(summary.requests).toBeGreaterThan(0);
    expect(summary.tokens.output).toBeGreaterThan(0);
    expect(summary.estimatedCost).toBeGreaterThan(0);
    expect(summary.currency).toBe("USD");
    expect(timeseries.points).toHaveLength(7);
    expect(breakdown.items.map((item) => item.key)).toEqual(["risk", "progress", "knowledge", "planning"]);
    for (const items of [timeseries.points, breakdown.items]) {
      expect(items.reduce((sum, item) => sum + item.requests, 0)).toBe(summary.requests);
      expect(items.reduce((sum, item) => sum + (item.estimatedCost ?? 0), 0)).toBeCloseTo(summary.estimatedCost!);
      for (const key of ["inputCacheHit", "inputCacheMiss", "output", "reasoning"] as const) {
        expect(items.reduce((sum, item) => sum + item.tokens[key], 0)).toBe(summary.tokens[key]);
      }
    }
  });
  it("filters each project and omits unknown project records", () => {
    const all = usage(query()).summary.requests;
    const a = usage(query({ project_id: "project-a" })).summary.requests;
    const b = usage(query({ project_id: "project-b" })).summary.requests;
    expect(a + b).toBe(all);
    expect(b).toBe(a * 2);
    expect(usage(query({ project_id: "unknown" })).breakdown.items).toEqual([]);
  });
  it("groups by fictional models without changing totals", () => {
    const result = usage(query({ group_by: "model" }));
    expect(result.breakdown.groupBy).toBe("model");
    expect(result.breakdown.items.map((item) => item.key)).toEqual(["mock-model-a", "mock-model-b"]);
    expect(result.breakdown.items.reduce((sum, item) => sum + item.requests, 0)).toBe(result.summary.requests);
    expect(result.summary).toEqual(usage(query()).summary);
  });
  it("uses inclusive date bounds and supports 30 days and empty ranges", () => {
    const month = usage(query({ start: "2026-09-14" }));
    expect(month.timeseries.points).toHaveLength(30);
    expect(month.summary.requests).toBeGreaterThan(usage(query()).summary.requests);
    const custom = usage(query({ start: "2026-10-10", end: "2026-10-11" }));
    expect(custom.timeseries.points.map((point) => point.day)).toEqual(["2026-10-10", "2026-10-11"]);
    const empty = usage(query({ start: "2020-01-01", end: "2020-01-02" }));
    expect(empty.summary.requests).toBe(0);
    expect(empty.summary.tokens).toEqual({ inputCacheHit: 0, inputCacheMiss: 0, output: 0, reasoning: 0 });
    expect(empty.summary.estimatedCost).toBe(0);
    expect(empty.timeseries.points).toEqual([]);
    expect(empty.breakdown.items).toEqual([]);
  });
});
