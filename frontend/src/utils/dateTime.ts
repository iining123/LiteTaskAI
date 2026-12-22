/**
 * Date/time helpers for the backend's timezone-less (UTC) timestamps.
 * Everything here works with the browser's local calendar so displayed
 * dates match what the user expects in their own timezone.
 */
const TIMEZONE_SUFFIX = /(?:z|[+-]\d{2}:?\d{2})$/i;

/**
 * Parses API timestamps whose timezone-less values are stored and returned as UTC.
 * Explicit offsets are preserved so this remains compatible if the backend starts
 * returning ISO timestamps with `Z` or an offset in the future.
 */
export function parseUtcDate(value: string): Date {
  const normalized = value.trim();
  return new Date(
    TIMEZONE_SUFFIX.test(normalized) ? normalized : `${normalized}Z`
  );
}

/** Formats a Date as YYYY-MM-DD using the browser's local calendar date. */
export function formatLocalDate(value: Date): string {
  const year = value.getFullYear();
  const month = String(value.getMonth() + 1).padStart(2, "0");
  const day = String(value.getDate()).padStart(2, "0");
  return `${year}-${month}-${day}`;
}
