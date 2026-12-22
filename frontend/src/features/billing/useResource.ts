import { useEffect, useState } from "react";

/** Discard responses from an old workspace/filter and retain data during background refreshes. */
export function useResource<T>(load: () => Promise<T>, revision = 0) {
  const [state, setState] = useState<{ data?: T; error?: unknown; loading: boolean; updatedAt?: string }>({ loading: true });
  useEffect(() => {
    let active = true;
    async function run() {
      setState(current => ({ ...current, error: undefined, loading: true }));
      try { const data = await load(); if (active) setState({ data, loading: false, updatedAt: new Date().toISOString() }); }
      catch (error) { if (active) setState(current => ({ ...current, error, loading: false })); }
    }
    void run();
    return () => { active = false; };
  }, [load, revision]);
  return state;
}
