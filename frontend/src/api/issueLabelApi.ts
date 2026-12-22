import request from "../utils/request";

/** Issue labels API client: CRUD for a project's label set. */

export type IssueLabel = {
  id: string;
  projectId: string;
  name: string;
  color?: string;
};

export type IssueLabelPayload = {
  name: string;
  color?: string;
};

/** Lists all labels configured for a project. */
export const listIssueLabels = (projectId: string) => {
  return request.get(`/projects/${projectId}/issue-labels`) as Promise<
    IssueLabel[]
  >;
};

/** Creates a new project label. */
export const createIssueLabel = (
  projectId: string,
  payload: IssueLabelPayload
) => {
  return request.post(
    `/projects/${projectId}/issue-labels`,
    payload
  ) as Promise<IssueLabel>;
};

/** Renames/repaints an existing label. */
export const updateIssueLabel = (
  labelId: string,
  payload: IssueLabelPayload
) => {
  return request.patch(
    `/issue-labels/${labelId}`,
    payload
  ) as Promise<IssueLabel>;
};

/** Deletes a label (it is removed from every task that uses it). */
export const deleteIssueLabel = (labelId: string) => {
  return request.delete(`/issue-labels/${labelId}`);
};
