package com.litetask.infra.domain.file;

/** What a file is bound to — drives download authorization. */
public enum FileBindingType {
    /** targetId = issueId */
    ISSUE_ATTACHMENT,
    /** targetId = projectId (document belongs to project) */
    PROJECT_DOCUMENT,
    /** targetId = userId */
    AVATAR,
    /** targetId = workspaceId or projectId */
    ICON
}
