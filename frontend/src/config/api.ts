/**
 * API endpoint configuration.
 *
 * The backend origin can be overridden at build/run time through the
 * `VITE_API_ORIGIN` environment variable; it defaults to the local dev
 * backend. Trailing slashes are stripped so URL construction below never
 * produces a double slash.
 */

const configuredApiOrigin = import.meta.env.VITE_API_ORIGIN;

/** Full backend origin, e.g. `http://localhost:8080` (no trailing slash). */
export const API_ORIGIN = (
  configuredApiOrigin === undefined
    ? "http://localhost:8080"
    : configuredApiOrigin
).replace(/\/+$/, "");

/** Base path all REST calls are prefixed with, e.g. `http://localhost:8080/api/v1`. */
export const API_BASE_URL = `${API_ORIGIN}/api/v1`;
