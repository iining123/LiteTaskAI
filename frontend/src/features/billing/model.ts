import dayjs from "dayjs";
import utc from "dayjs/plugin/utc";
import timezone from "dayjs/plugin/timezone";
import type { WorkspaceMember } from "../../api/workspaceApi";
import type { MemberUsage, UsageRequest } from "./types";
import type { TokenUsage } from "../agent-system/types";

dayjs.extend(utc);
dayjs.extend(timezone);
export const number = (value: number) => new Intl.NumberFormat("en-AU").format(value);
export const tokenTotal = (value: TokenUsage) => value.inputCacheHit + value.inputCacheMiss + value.output + value.reasoning;
export const zoned = (value: string, tz: string, format = "D MMM YYYY") => dayjs(value).tz(tz).locale("en").format(format);
export const todayIn = (tz: string) => dayjs().tz(tz).format("YYYY-MM-DD");
export function recentRange(days: number, tz: string) {
  const end = todayIn(tz);
  return { start: dayjs(end).subtract(days - 1, "day").format("YYYY-MM-DD"), end };
}
export function daysToReset(reset: string, tz: string) {
  // Compare local calendar days, not 24-hour intervals across daylight-saving changes.
  return Math.max(0, dayjs(zoned(reset, tz, "YYYY-MM-DD")).diff(dayjs(todayIn(tz)), "day"));
}
export function validRange(start: string, end: string, today: string) {
  const valid = (s: string) => /^\d{4}-\d{2}-\d{2}$/.test(s) && dayjs(s).isValid() && dayjs(s).format("YYYY-MM-DD") === s;
  return valid(start) && valid(end) && start <= end && end <= today;
}
export function validCap(value: string) {
  return /^\d+$/.test(value.trim()) && Number.isSafeInteger(Number(value)) && Number(value) >= 0;
}
export function mergeMembers(people: WorkspaceMember[], usage: MemberUsage[], defaultCap: number | null) {
  // Billing omits inactive members; restore them from core with the effective workspace default.
  const byUser = new Map(usage.map(item => [item.userId, item]));
  return people.map(person => ({ ...person, usage: byUser.get(person.userId) ?? {
    userId: person.userId, used: 0, held: 0, cap: defaultCap,
    capSource: defaultCap === null ? null : "DEFAULT", available: defaultCap,
  } as MemberUsage })).sort((a, b) => b.usage.used - a.usage.used);
}
export function requestLabels(item: UsageRequest) {
  // Section 3.7 platform_pays identifies uncharged failures; cancellation alone does not.
  return [(item.terminationReason !== null && ["REQUEST_FAILED", "STALE_REQUEST", "ADMISSION_FAILED"].includes(item.terminationReason)) && "Not charged",
    !item.metered && "Includes unmetered usage"].filter(Boolean) as string[];
}
