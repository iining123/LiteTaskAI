# Sprint 2 P6: AI Usage

The live `/ai-usage` page uses the existing authenticated application shell and the reviewed English P6 layout. `AIUsagePage.tsx` delegates to `UsageDashboard.tsx`. No amount, currency or platform model-cost field is rendered.

## Backend handoff

- P1: overview, members, individual/default member caps under `/api/v1/billing/workspaces/{workspaceId}`. Overview supplies the authoritative period, effective allowance, available balance and IANA timezone.
- Core: all pages of workspaces, projects and members; `admin-access` determines presentation (200 grants it; 403 hides administrator sections; other failures stay visible as errors). Backend services remain responsible for authorization.
- P5: summary/timeseries/requests always use `workspace_id`, `tz` and `scope=me`; project filtering is workspace-local. Requests explicitly request five items per page to match the reviewed UI. Agent/model breakdown uses `scope=workspace`, the current billing period, and no personal project filter.
- Gateway: `/api/v1/billing/**` forwards unchanged to `${LITETASK_BILLING_URL:http://billing-service:8085}`, retaining existing global JWT and trace filters. The browser sends only bearer authentication and a request ID, never trusted identity headers.

The client accepts direct P1/P5 JSON and the existing Java core success envelope. Failed calls retain codes/traces and never become fake zero balances. Overview alone refreshes every 30 seconds while visible and on returning to the tab; other queries load on entry, their relevant filters, explicit refresh, or successful cap changes.

## Reviewed behavior

- All members see workspace quota, reset date/time/timezone, their own usage, personal daily activity and personal request history. Owner/Admin additionally see member usage, default caps and workspace grouping.
- Dates use Day.js utc/timezone plugins, not browser-local timestamps or fixed offsets. The frontend displays billing's period rather than computing a subscription/reset schedule. Custom dates use English Ant Design calendars, mutually inclusive bounds, no future dates, pointer cursors and an Apply button. A same-day range is valid.
- Billing omissions are filled from the paginated core member catalog with zero usage and the effective default. Rows are sorted by usage; no Owner-limit action is exposed. Zero is a valid limit; invalid, negative, fractional and unsafe integers cannot be saved.
- Per section 3.3, `cap: null` on an individual clears the override and restores the workspace default. The individual dialog therefore says **Use workspace default** and explains its value; an individual cannot become unlimited through this operation while a finite default exists. `cap: null` on the default endpoint means **No limit**. Default changes preserve explicit overrides.
- Finite combined caps exceeding workspace allowance produce a warning, not a blocked save. Negative availability is retained and styled as over quota.
- Request failures with platform-paid termination reasons (`REQUEST_FAILED`, `STALE_REQUEST`, `ADMISSION_FAILED`, section 3.7) show **Not charged**. `metered=false` independently shows **Includes unmetered usage**. User cancellation alone is not assumed free. This follows the current frozen contract, which does not return a `charged` or `payer` field; changes to payer policy require a coordinated P1/P5 contract update.
- Search/result filters explicitly apply to the current server page: P5's contract has no search/status query parameters. Pagination totals remain the backend's totals.
- Shared chat/task result errors handle 40201/40203/42902 in English and show copyable trace IDs from HTTP or SSE. For 40201 the UI resolves the project's workspace and fetches overview to display the returned reset time; lookup failure retains useful quota guidance. No retry is automatic.

## Local review and checks

```bash
npm run dev -- --host 127.0.0.1 --port 5187 --strictPort
npm test
npm run build
npm run lint
```

Visit `/__dev/billing-mock` for the **same React page**, with explicit Member/Admin/Owner and normal/overdrawn/no-cap/empty/unavailable scenarios. Its contract-shaped client is local and in memory; changing a scenario resets saved preview limits. This route is development-only, outside authentication, and tree-shaken from production. The live page never imports the fixtures or falls back to them. No service credentials or real model calls are needed for this preview.

The backend checkout currently has no billing-service or new P5 request-history implementation. UI/client/config tests and the development preview can complete independently; actual charging, permission enforcement across services, settlements and cross-user updates require P1/P5 deployment and subsequent live integration. P6 follows the supplied shared samples and does not implement P1-P5 backend behavior.

## Runtime contracts and shared-sample tests

`contracts.ts` strictly validates every P1/P5 success response before the live client returns it: overview, members, individual/default cap saves, summary, timeseries, breakdown and request history. Validation recursively rejects additional or missing fields, incorrect types, invalid enums, invalid dates/timezones/UUIDs, unsafe/fractional/negative counters and invalid pagination. Nullable values, zero caps, negative available balances and zero cost estimates retain their documented meaning. The overview's availability arithmetic and request status/termination-reason consistency are also checked. Core catalogs retain their existing Java envelope handling; P1/P5 responses must use their documented direct JSON shape.

Malformed payloads become retriable `BillingApiError`s with a field path and the gateway's response-header trace when available; payload values/private question text are not placed in diagnostic messages. They do not become zero balances or unvalidated UI state. TypeScript assertions occur only after the runtime checks.

Tests directly import JSON from `backend/contracts/fixtures/` using `src/test/billingFixtures.ts`; no response files are copied into frontend. This is the unchanged 28-file baseline supplied in `shared_tests/contracts/fixtures/`, including all 17 P6-relevant request/response examples. Tests cover its five overview scenarios, members/cap responses, all four P5 endpoints, empty request history and negative boundary cases. Additional zero/clear/invalid values are created in memory from shared shapes, without adding alternative golden JSON. Missing expected samples fail tests; no test is skipped and no generated-mock fallback masks their absence.

The source `shared_tests` folder is preserved. Earlier P6 provisional samples and the duplicate `team_handoff` snapshot have been archived outside this repository; the active tests share one canonical directory. `teamBillingFixtures.ts` only re-exports the canonical loader for compatibility and loads no separate data. Existing CI rules trigger checks on shared-fixture edits. The independent development preview remains in memory, and the live application never loads test JSON. Producer-side output equality and live service integration still require P1/P5 validation.

### P6 additions to the shared baseline

`contracts.test.ts` owns schema validation and boundary mutations. `sharedFixtures.test.tsx` owns real-client validation and shared-scenario rendering, including backend-owned reset dates, workspace timezone, member completion/Owner protection, charts and empty history. `teamFixtures.test.tsx` adds browser-specific checks against the four shared request examples plus search/filter, nullable details and isolated section errors; it no longer repeats the full schema/scenario suite. `src/test/billingSharedHarness.ts` shares unchanged billing responses between UI tests and supplies only the unrelated core catalogs locally.

The supplied `usage_stats/requests.json` contains null `messagePreview`, `status` and `terminationReason`. Frontend types and runtime validation explicitly accept these nullable fields, retain strict validation for present values, and preserve the raw response. Rows and details display **Preview unavailable** and **Unavailable**; search, result filtering and opening details remain safe. Missing metadata never implies a successful, failed or uncharged request. P1/P5 should keep the written contract and producer tests aligned with these supplied examples.
