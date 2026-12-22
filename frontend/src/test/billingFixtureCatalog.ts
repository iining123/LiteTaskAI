/** Explicit P6 inputs from the shared baseline; other modules and historical files may coexist. */
export const requiredBillingSamplePaths = [
  ...["member", "admin", "overdrawn", "unlimited", "empty", "request"].map(name => `billing_overview/${name}.json`),
  ...["billing_members", "billing_member_caps", "billing_default_cap"].flatMap(folder => ["request", "response"].map(name => `${folder}/${name}.json`)),
  ...["summary", "timeseries", "breakdown", "requests", "requests_empty"].map(name => `usage_stats/${name}.json`),
].sort();

export function createBillingFixtureCatalog(imported: Record<string, unknown>) {
  const allowed = new Set(requiredBillingSamplePaths);
  const missing = (path: string) => new Error(`Missing shared billing fixture: backend/contracts/fixtures/${path}`);
  // A legacy file must never substitute for an absent shared-baseline input.
  for (const path of allowed) if (!Object.hasOwn(imported, path)) throw missing(path);
  return {
    paths: [...requiredBillingSamplePaths],
    responsePaths: requiredBillingSamplePaths.filter(path => !path.endsWith("/request.json")),
    read(path: string): unknown {
      if (!allowed.has(path)) throw missing(path);
      // Negative tests mutate independent data, never cached shared JSON.
      return structuredClone(imported[path]);
    },
  };
}
