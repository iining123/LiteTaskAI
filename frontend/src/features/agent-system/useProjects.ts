import { useEffect, useState } from "react";
import { listWorkspaces, type PageResult } from "../../api/workspaceApi";
import { listWorkspaceProjects, type Project } from "../../api/projectApi";
import request from "../../utils/request";

/** Use the existing business APIs, including later pages, for AI project selectors. */
export function useProjects() {
  const [projects, setProjects] = useState<Project[]>([]);
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState("");
  const [revision, setRevision] = useState(0);
  useEffect(() => {
    let active = true;
    setLoading(true);
    setError("");
    async function load() {
      let workspacePage = await listWorkspaces({ page: 1, size: 50 });
      const workspaces = [...workspacePage.items];
      while (workspacePage.hasNext) {
        workspacePage = await listWorkspaces({ page: workspacePage.page + 1, size: 50 });
        workspaces.push(...workspacePage.items);
      }
      const groups = await Promise.all(workspaces.map(async (workspace) => {
        let page = await listWorkspaceProjects(workspace.id);
        const items = [...page.items];
        while (page.hasNext) {
          page = await request.get(`/workspaces/${workspace.id}/projects`, {
            params: { page: page.page + 1, size: 50 },
          }) as PageResult<Project>;
          items.push(...page.items);
        }
        return items;
      }));
      if (active) setProjects([...new Map(groups.flat().map((project) => [project.id, project])).values()]);
    }
    void load().catch((failure) => {
      if (active) setError(failure instanceof Error ? failure.message : "Failed to load projects.");
    }).finally(() => { if (active) setLoading(false); });
    return () => { active = false; };
  }, [revision]);
  return { projects, loading, error, retry: () => setRevision((value) => value + 1) };
}
