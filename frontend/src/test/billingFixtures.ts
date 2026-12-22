import { createBillingFixtureCatalog } from "./billingFixtureCatalog";

/** Import backend JSON once; select only the agreed P6 inputs, even if old files still exist in CI. */
const imported = import.meta.glob<unknown>([
  "../../../backend/contracts/fixtures/billing_overview/{member,admin,overdrawn,unlimited,empty,request}.json",
  "../../../backend/contracts/fixtures/{billing_members,billing_member_caps,billing_default_cap}/{request,response}.json",
  "../../../backend/contracts/fixtures/usage_stats/{summary,timeseries,breakdown,requests,requests_empty}.json",
], { eager: true, import: "default" });
const prefix = "../../../backend/contracts/fixtures/";
const catalog = createBillingFixtureCatalog(Object.fromEntries(Object.entries(imported).map(([path, value]) => [path.slice(prefix.length), value])));
export const billingSamplePaths = catalog.paths;
export const billingFixturePaths = catalog.responsePaths;
export const billingFixture = catalog.read;
