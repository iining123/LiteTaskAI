import request from "../utils/request";
import type { PageResult, WorkspaceMember } from "./workspaceApi";

/** Projects API client: CRUD plus project-scoped membership. */

export type ProjectRole = "PROJECT_ADMIN" | "DEVELOPER" | "VIEWER";

export type Project = {
  id: string;
  workspaceId: string;
  name: string;
  identifier: string;
  description?: string;
  status: string;
  currentUserRole?: string;
  defaultStatesCreated?: boolean;
  createdAt?: string;
};

export type CreateProjectPayload = {
  name: string;
  identifier: string;
  description?: string;
};

/** Returns the first page of a workspace's projects (used for lightweight lists). */
export const getProjects = async (workspaceId: string) => {
    return await request.get(`/workspaces/${workspaceId}/projects`, {
      params: { page: 1, size: 20 },
    }) as { items: Project[] };
  };

/** Lists a workspace's projects (paged). */
export const listWorkspaceProjects = (workspaceId: string) => {
  return request.get(`/workspaces/${workspaceId}/projects`, {
    params: { page: 1, size: 50 },
  }) as Promise<PageResult<Project>>;
};

/** Creates a new project inside a workspace. */
export const createProject = (
  workspaceId: string,
  payload: CreateProjectPayload
) => {
  return request.post(
    `/workspaces/${workspaceId}/projects`,
    payload
  ) as Promise<Project>;
};

/** Returns a single project's details. */
export const getProjectDetail = (projectId: string) => {
  return request.get(`/projects/${projectId}`) as Promise<Project>;
};

/** Deletes a project and its issues. */
export const deleteProject = (projectId: string) => {
  return request.delete(`/projects/${projectId}`);
};

/** Lists a project's members (paged, optionally keyword-filtered). */
export const listProjectMembers = (
  projectId: string,
  params: { page?: number; size?: number; keyword?: string } = {}
) => {
  return request.get(`/projects/${projectId}/members`, {
    params: { page: 1, size: 50, ...params },
  }) as Promise<PageResult<WorkspaceMember>>;
};

/** Adds a user to a project with the given role. */
export const addProjectMember = (
  projectId: string,
  payload: { userId: string; role: ProjectRole }
) => {
  return request.post(
    `/projects/${projectId}/members`,
    payload
  ) as Promise<WorkspaceMember>;
};

/** Changes a project member's role. */
export const updateProjectMemberRole = (
  projectId: string,
  memberId: string,
  role: ProjectRole
) => {
  return request.patch(`/projects/${projectId}/members/${memberId}`, {
    role,
  }) as Promise<WorkspaceMember>;
};

/** Removes a user from a project. */
export const removeProjectMember = (projectId: string, memberId: string) =>
  request.delete(`/projects/${projectId}/members/${memberId}`);
