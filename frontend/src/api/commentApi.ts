import request from "../utils/request";
import type { PageResult } from "./workspaceApi";

/** Issue comments API client. */

export type IssueComment = {
  id: string;
  issueId: string;
  author?: {
    userId: string;
    displayName?: string;
  };
  content: string;
  mentions?: Array<{
    userId: string;
    displayName?: string;
  }>;
  reactions?: Array<{
    userId: string;
    displayName?: string;
    emoji: string;
    createdAt?: string;
  }>;
  createdAt?: string;
  updatedAt?: string;
};

export type CreateCommentPayload = {
  content: string;
  mentionedUserIds?: string[];
};

/** Lists an issue's comments (paged). */
export const listIssueComments = (
  issueId: string,
  params = { page: 1, size: 20 }
) => {
  return request.get(`/issues/${issueId}/comments`, {
    params,
  }) as Promise<PageResult<IssueComment>>;
};

/** Adds a comment to an issue, optionally notifying mentioned users. */
export const createIssueComment = (
  issueId: string,
  payload: CreateCommentPayload
) => {
  return request.post(
    `/issues/${issueId}/comments`,
    payload
  ) as Promise<IssueComment>;
};
