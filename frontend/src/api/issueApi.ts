import request from "../utils/request";
import type { PageResult } from "./workspaceApi";

/** Issues (tasks) API client: CRUD, state transitions, and project issue lists. */

export type IssueState = {
  id: string;
  projectId: string;
  name: string;
  category: string;
  color: string;
  sortOrder: number;
  isDefault: boolean;
};

export type Issue = {
  id: string;
  workspaceId?: string;
  projectId: string;
  number?: number;
  issueKey?: string;
  title: string;
  state?: {
    id: string;
    name: string;
    category: string;
  };
  priority?: "URGENT" | "HIGH" | "MEDIUM" | "LOW";
  assignees?: Array<{
    userId: string;
    displayName?: string;
    avatarUrl?: string;
  }>;
  labels?: Array<{
    id: string;
    name: string;
    color?: string;
  }>;
  dueDate?: string;
  commentCount?: number;
  attachmentCount?: number;
  createdAt?: string;
  updatedAt?: string;
};

export type CreateIssueParams = {
  title: string;
  description?: string;
  stateId?: string;
  priority?: "URGENT" | "HIGH" | "MEDIUM" | "LOW";
  assigneeIds?: string[];
  labelIds?: string[];
  startDate?: string;
  dueDate?: string;
};
export type UpdateIssueParams = {
    title?: string;
    description?: string;
    priority?: "URGENT" | "HIGH" | "MEDIUM" | "LOW";
    startDate?: string;
    dueDate?: string | null;
  };

export type IssueActivity = {
  id: string;
  issueId: string;
  actor?: {
    userId: string;
    displayName?: string;
  };
  activityType: string;
  oldValue?: string;
  newValue?: string;
  metadata?: string;
  createdAt?: string;
};

export type IssueDetail = Issue & {
  description?: string;
  createdBy?: {
    userId: string;
    displayName?: string;
  };
  startDate?: string;
  subscribed?: boolean;
  activities?: IssueActivity[];
};

/** Updates editable fields (title, description, priority, dates) of an issue. */
export const updateIssue = async (issueId: string, data: UpdateIssueParams) => {
    return await request.patch(`/issues/${issueId}`, data) as Issue;
    };

/** Returns the workflow states available for a project. */
export const getIssueStates = async (projectId: string) => {
    return await request.get(`/projects/${projectId}/issue-states`) as IssueState[];
  };

/** Returns the first page of a project's issues (used for lightweight lists). */
export const getIssues = async (projectId: string) => {
    return await request.get(`/projects/${projectId}/issues`, {
      params: { page: 1, size: 100 },
    }) as { items: Issue[] };
};

export type IssueListParams = {
  page?: number;
  size?: number;
  stateId?: string;
  assigneeId?: string;
  labelId?: string;
  priority?: string;
  keyword?: string;
  createdBy?: string;
  dueBefore?: string;
  dueAfter?: string;
  sort?: string;
};

/** Lists a project's issues with filtering and pagination. */
export const listProjectIssues = (
  projectId: string,
  params: IssueListParams = { page: 1, size: 100 }
) => {
  return request.get(`/projects/${projectId}/issues`, {
    params: { page: 1, size: 100, ...params },
  }) as Promise<PageResult<Issue>>;
};

/** Creates a new issue inside a project. */
export const createIssue = async (projectId: string, data: CreateIssueParams) => {
    return await request.post(`/projects/${projectId}/issues`, data) as Issue;
  };

/** Moves an issue to a different workflow state. */
export const updateIssueState = async (issueId: string, stateId: string) => {
    return await request.patch(`/issues/${issueId}/state`, { stateId }) as Issue;
  };

/** Deletes an issue. */
  export const deleteIssue = async (issueId: string) => {
    return await request.delete(`/issues/${issueId}`);
  };

/** Returns a project's workflow states (equivalent to {@link getIssueStates}). */
export const listProjectIssueStates = (projectId: string) => {
  return request.get(`/projects/${projectId}/issue-states`) as Promise<
    IssueState[]
  >;
};

/** Returns a single issue including description, creator, and activity. */
export const getIssueDetail = (issueId: string) => {
  return request.get(`/issues/${issueId}`) as Promise<IssueDetail>;
};

/** Replaces the assignees on an issue. */
export const updateIssueAssignees = (
  issueId: string,
  assigneeIds: string[]
) => {
  return request.patch(`/issues/${issueId}/assignees`, {
    assigneeIds,
  }) as Promise<Issue>;
};

/** Replaces the labels on an issue. */
export const updateIssueLabels = (
  issueId: string,
  labelIds: string[]
) => {
  return request.patch(`/issues/${issueId}/labels`, {
    labelIds,
  }) as Promise<IssueDetail>;
};
