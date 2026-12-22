import type { BillingOverview, MemberUsage, UsageRequests, MemberCapUpdate, DefaultCapUpdate } from "./types";
import type { UsageBreakdownView, UsageSummaryView, UsageTimeseriesView } from "../agent-system/types";

type Check = (value: unknown, path: string) => void;
type Shape = Record<string, Check>;
export class ContractValidationError extends Error {
  readonly path: string;
  constructor(path: string, problem: string) {
    // Report field paths rather than response contents, which may contain private questions.
    super(`Invalid server response at ${path}: ${problem}.`);
    this.name = "ContractValidationError"; this.path = path;
  }
}
const fail = (path: string, problem: string): never => { throw new ContractValidationError(path, problem); };
const record = (value: unknown, path: string): Record<string, unknown> => {
  if (!value || typeof value !== "object" || Array.isArray(value)) return fail(path, "expected an object");
  return value as Record<string, unknown>;
};
const object = (shape: Shape): Check => (value, path) => {
  const data = record(value, path);
  for (const key of Object.keys(data)) if (!Object.hasOwn(shape, key)) fail(`${path}.${key}`, "unexpected field");
  for (const [key, check] of Object.entries(shape)) {
    if (!Object.hasOwn(data, key)) fail(`${path}.${key}`, "missing required field");
    check(data[key], `${path}.${key}`);
  }
};
const text: Check = (value, path) => { if (typeof value !== "string") fail(path, "expected a string"); };
const bool: Check = (value, path) => { if (typeof value !== "boolean") fail(path, "expected a boolean"); };
const signedInteger: Check = (value, path) => { if (!Number.isSafeInteger(value)) fail(path, "expected a safe integer"); };
const integer: Check = (value, path) => { signedInteger(value, path); if ((value as number) < 0) fail(path, "expected a nonnegative integer"); };
const positive: Check = (value, path) => { integer(value, path); if (value === 0) fail(path, "expected an integer of at least 1"); };
// Legacy estimates are nullable floats, not billing counters; P6 does not invent pricing constraints.
const amount: Check = (value, path) => { if (typeof value !== "number" || !Number.isFinite(value)) fail(path, "expected a finite number"); };
const nullable = (check: Check): Check => (value, path) => { if (value !== null) check(value, path); };
const enumeration = (...values: string[]): Check => (value, path) => { if (typeof value !== "string" || !values.includes(value)) fail(path, `expected one of ${values.join(", ")}`); };
const array = (check: Check, max = Infinity): Check => (value, path) => {
  if (!Array.isArray(value)) return fail(path, "expected an array");
  if (value.length > max) fail(path, `expected no more than ${max} items`);
  value.forEach((item, index) => check(item, `${path}[${index}]`));
};
const day: Check = (value, path) => {
  if (typeof value !== "string" || !/^\d{4}-\d{2}-\d{2}$/.test(value) || !Number.isFinite(Date.parse(value))
    || new Date(value).toISOString().slice(0, 10) !== value) fail(path, "expected a real YYYY-MM-DD calendar date");
};
const timestamp: Check = (value, path) => {
  if (typeof value !== "string" || !/^\d{4}-\d{2}-\d{2}T(?:[01]\d|2[0-3]):[0-5]\d:[0-5]\d(?:\.\d+)?(?:Z|[+-](?:[01]\d|2[0-3]):[0-5]\d)$/.test(value)
    || !Number.isFinite(Date.parse(value))) return fail(path, "expected an ISO timestamp with an offset");
  day(value.slice(0, 10), path);
};
const uuid: Check = (value, path) => {
  if (typeof value !== "string" || !/^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/.test(value)) fail(path, "expected a lowercase UUID");
};
const timezone: Check = (value, path) => {
  text(value, path);
  if (!value || (value !== "UTC" && !(value as string).includes("/"))) fail(path, "expected an IANA timezone");
  try { new Intl.DateTimeFormat("en", { timeZone: value as string }).format(0); }
  catch { fail(path, "expected an IANA timezone"); }
};
const capSource = nullable(enumeration("MEMBER", "DEFAULT"));
const memberShape: Shape = { used: integer, held: integer, cap: nullable(integer), capSource, available: nullable(signedInteger) };
const tokens = object({ inputCacheHit: integer, inputCacheMiss: integer, output: integer, reasoning: integer });
const rangeShape: Shape = { start: day, end: day };
const orderedRange: Check = (value, path) => {
  const data = record(value, path);
  if ((data.start as string) > (data.end as string)) fail(`${path}.end`, "must be on or after start");
};
function parse<T>(value: unknown, name: string, check: Check, after?: Check): T {
  check(value, name); after?.(value, name);
  // The assertion is reached only after exact recursive runtime validation; no coercion/defaulting.
  return value as T;
}
const memberRelations: Check = (value, path) => {
  const data = record(value, path);
  if (data.cap === null) {
    if (data.available !== null) fail(path, "unlimited allowance requires null available");
  } else {
    if (data.available !== (data.cap as number) - (data.used as number) - (data.held as number)) fail(path, "allowance must match cap minus used and held");
  }
};
const member: Check = (value, path) => { object({ userId: uuid, ...memberShape })(value, path); memberRelations(value, path); };

export const parseOverview = (value: unknown) => parse<BillingOverview>(value, "overview", object({
  planName: text, unit: enumeration("token"),
  period: object({ key: day, start: timestamp, nextResetAt: timestamp, timezone }),
  workspace: object({ limit: integer, used: integer, held: integer, available: signedInteger }),
  me: object(memberShape), defaultMemberCap: nullable(integer), policyVersion: text,
}), (value, path) => {
  const data = record(value, path), quota = record(data.workspace, `${path}.workspace`), period = record(data.period, `${path}.period`);
  if (quota.available !== (quota.limit as number) - (quota.used as number) - (quota.held as number)) fail(`${path}.workspace.available`, "must equal limit minus used and held");
  if (Date.parse(period.start as string) >= Date.parse(period.nextResetAt as string)) fail(`${path}.period.nextResetAt`, "must follow period start");
  memberRelations(data.me, `${path}.me`);
});
export const parseMembers = (value: unknown) => parse<{ periodKey: string; items: MemberUsage[] }>(value, "members", object({ periodKey: day, items: array(member, 500) }));
export const parseMemberCap = (value: unknown) => parse<MemberCapUpdate>(value, "memberCap", object({ userId: uuid, cap: nullable(integer), capSource }));
export const parseDefaultCap = (value: unknown) => parse<DefaultCapUpdate>(value, "defaultCap", object({ cap: nullable(integer) }));
export const parseSummary = (value: unknown) => parse<UsageSummaryView>(value, "summary", object({ ...rangeShape, requests: integer, modelCalls: integer, toolCalls: integer, tokens, estimatedCost: nullable(amount), currency: text }), orderedRange);
export const parseTimeseries = (value: unknown) => parse<UsageTimeseriesView>(value, "timeseries", object({ ...rangeShape,
  points: array(object({ day, requests: integer, tokens, estimatedCost: nullable(amount) })),
}), orderedRange);
export const parseBreakdown = (value: unknown) => parse<UsageBreakdownView>(value, "breakdown", object({ ...rangeShape,
  groupBy: enumeration("agent", "model", "tool", "project"), items: array(object({ key: text, requests: integer, calls: integer, tokens, estimatedCost: nullable(amount) })),
}), orderedRange);
const request: Check = (value, path) => {
  object({ requestId: uuid, startedAt: timestamp, messagePreview: nullable(text), mode: text,
    status: nullable(enumeration("SUCCEEDED", "PARTIAL", "FAILED", "CANCELLED")),
    terminationReason: nullable(enumeration("ANSWER_SAVED", "USER_CANCELLED", "REQUEST_FAILED", "STALE_REQUEST", "ADMISSION_FAILED")), tokens, metered: bool })(value, path);
  const data = record(value, path);
  if (data.messagePreview !== null && Array.from(data.messagePreview as string).length > 80) fail(`${path}.messagePreview`, "must contain at most 80 characters");
  // Preserve missing metadata as null; validate the known status/reason pair only when both exist.
  if (data.status === null || data.terminationReason === null) return;
  const allowed = data.terminationReason === "ANSWER_SAVED" ? ["SUCCEEDED", "PARTIAL"] : data.terminationReason === "USER_CANCELLED" ? ["CANCELLED"] : ["FAILED"];
  if (!allowed.includes(data.status as string)) fail(`${path}.status`, "does not match terminationReason");
};
export const parseRequests = (value: unknown) => parse<UsageRequests>(value, "requests", object({ ...rangeShape, page: positive, size: positive, total: integer, items: array(request, 100) }), (value, path) => {
  orderedRange(value, path);
  const data = record(value, path), count = (data.items as unknown[]).length;
  if ((data.size as number) > 100 || count > (data.size as number) || count > (data.total as number)) fail(path, "invalid pagination bounds");
});
