import request from "../utils/request";

/** Workspaces API client: CRUD plus workspace-scoped membership. */

export type Workspace = {
  id: string;
  name: string;
  description?: string;
  role?: string;
  currentUserRole?: string;
  iconFileId?: string;
  iconUrl?: string;
  createdAt?: string;
};

/** Standard paged response shape used across every list endpoint. */
export type PageResult<T> = {
  items: T[];
  page: number;
  size: number;
  total: number;
  totalPages: number;
  hasNext: boolean;
};

export type WorkspaceMember = {
  id: string;
  workspaceId?: string;
  projectId?: string;
  userId: string;
  email?: string;
  displayName?: string;
  avatarUrl?: string;
  role: string;
  joinedAt?: string;
};

export type CreateWorkspacePayload = {
  name: string;
  description?: string;
};

export type UpdateWorkspacePayload = {
  name?: string;
  description?: string;
  iconFileId?: string;
};
export type WorkspaceRole = "OWNER" | "ADMIN" | "MEMBER" | "VIEWER";

export type AddWorkspaceMemberPayload = {
  email: string;
  role: WorkspaceRole;
};

/** Returns the first page of the current user's workspaces. */
export const getWorkspaces = async () => {
    return await request.get("/workspaces", {
      params: { page: 1, size: 20 },
    }) as { items: Workspace[] };
  };

/** Lists the current user's workspaces (paged). */
export const listWorkspaces = (params = { page: 1, size: 20 }) => {
  return request.get("/workspaces", { params }) as Promise<PageResult<Workspace>>;
};

/** Creates a new workspace owned by the current user. */
export const createWorkspace = (payload: CreateWorkspacePayload) => {
  return request.post("/workspaces", payload) as Promise<Workspace>;
};

/** Updates a workspace's name, description, or icon. */
export const updateWorkspace = (
  workspaceId: string,
  payload: UpdateWorkspacePayload
) => {
  return request.patch(`/workspaces/${workspaceId}`, payload) as Promise<Workspace>;
};

/** Deletes a workspace (and, by default, its projects). */
export const deleteWorkspace = (workspaceId: string) => {
  return request.delete(`/workspaces/${workspaceId}`);
};

/** Lists a workspace's members (paged, optionally keyword-filtered). */
export const listWorkspaceMembers = (
  workspaceId: string,
  params: { page?: number; size?: number; keyword?: string } = {}
) => {
  return request.get(`/workspaces/${workspaceId}/members`, {
    params: { page: 1, size: 50, ...params },
  }) as Promise<PageResult<WorkspaceMember>>;
};

/** Adds a registered user to a workspace by email. */
export const addWorkspaceMember = (
  workspaceId: string,
  payload: AddWorkspaceMemberPayload
) => {
  return request.post(
    `/workspaces/${workspaceId}/members`,
    payload
  ) as Promise<WorkspaceMember>;
};

/** Changes a workspace member's role. */
export const updateWorkspaceMemberRole = (
  workspaceId: string,
  memberId: string,
  role: WorkspaceRole
) => {
  return request.patch(`/workspaces/${workspaceId}/members/${memberId}`, {
    role,
  }) as Promise<WorkspaceMember>;
};

/** Removes a user from a workspace. */
export const removeWorkspaceMember = (
  workspaceId: string,
  memberId: string
) => request.delete(`/workspaces/${workspaceId}/members/${memberId}`);
