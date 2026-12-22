# Shared billing contract samples

The 28 JSON files in this directory are imported byte-for-byte from the supplied `shared_tests/contracts/fixtures/` baseline. Their paths, filenames, values and nullable fields are unchanged. The source workspace folder is not edited. This repository contains the complete baseline so GitLab does not need a sibling workspace folder.

## Ownership and P6 coverage

- `admit/` and `usage_recorded/`: shared P2/P3/P4/P5 inputs, retained unchanged. P6 does not implement or replace backend accounting tests.
- `billing_overview/`: five P1 response scenarios (`member`, `admin`, `overdrawn`, `unlimited`, `empty`) and the request example.
- `billing_members/`, `billing_member_caps/`, `billing_default_cap/`: P1 request and response examples.
- `usage_stats/`: P5 summary, timeseries, breakdown, requests and empty requests responses.

P6 imports the 17 relevant files directly from this directory through `frontend/src/test/billingFixtures.ts`. Request examples are checked at the browser/gateway boundary; the 13 response examples are parsed by the actual runtime validators. No duplicate frontend JSON or active `team_handoff` directory is required. Supplementary invalid/zero/clear boundary inputs are clones modified only in memory by tests, not changes to the shared examples.

The P5 request example contains null `messagePreview`, `status` and `terminationReason`. P6 preserves these values and displays **Preview unavailable** and **Unavailable**. Missing fields, wrong types, unsupported non-null enums and inconsistent known terminal status/reason pairs remain errors. Unknown metadata is not presented as success, failure or free usage. Non-null preview text remains limited to 80 Unicode characters.

## Test organization

- `contracts.test.ts`: shared response schemas and negative/boundary checks.
- `sharedFixtures.test.tsx`: actual client validation and dashboard rendering of shared scenarios.
- `teamFixtures.test.tsx`: additional P6 request-example, search/filter, nullable details and section-error interaction checks; it no longer repeats the full schema/scenario suite.
- `api.test.ts`: query serialization, authentication and client-only edge cases.

From `frontend`, run `npm test`, `npm run build` and `npm run lint`. Existing CI triggers on `backend/contracts/**/*` and runs the frontend tests. Commit this entire shared directory together with frontend tests; uploading only frontend will omit required test inputs. The former P6 provisional samples and duplicate handoff snapshot were preserved in a local workspace backup outside this repository, not deleted.

These checks demonstrate frontend compatibility with the supplied baseline. Equality with real P1/P5 server output, live charging, database/MQ behavior and server-enforced permissions require backend tests and subsequent integration. P1/P5 should keep the written contract and their producer tests aligned with the supplied nullable-field examples.
