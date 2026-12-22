-- V3: Comment collaboration — comments, mentions, reactions, subscribers

CREATE TABLE IF NOT EXISTS core.issue_comments (
    id UUID PRIMARY KEY,
    workspace_id UUID NOT NULL,
    project_id UUID NOT NULL,
    issue_id UUID NOT NULL,
    content TEXT NOT NULL,
    created_by UUID NOT NULL,
    updated_by UUID,
    deleted BOOLEAN NOT NULL DEFAULT FALSE,
    created_at TIMESTAMP NOT NULL,
    updated_at TIMESTAMP NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_issue_comments_issue ON core.issue_comments(issue_id);
CREATE INDEX IF NOT EXISTS idx_issue_comments_project ON core.issue_comments(project_id);

CREATE TABLE IF NOT EXISTS core.comment_mentions (
    id UUID PRIMARY KEY,
    comment_id UUID NOT NULL,
    issue_id UUID NOT NULL,
    mentioned_user_id UUID NOT NULL,
    created_at TIMESTAMP NOT NULL,
    updated_at TIMESTAMP NOT NULL
);
CREATE UNIQUE INDEX IF NOT EXISTS idx_comment_mentions_uniq ON core.comment_mentions(comment_id, mentioned_user_id);
CREATE INDEX IF NOT EXISTS idx_comment_mentions_comment ON core.comment_mentions(comment_id);
CREATE INDEX IF NOT EXISTS idx_comment_mentions_user ON core.comment_mentions(mentioned_user_id);

CREATE TABLE IF NOT EXISTS core.comment_reactions (
    id UUID PRIMARY KEY,
    comment_id UUID NOT NULL,
    user_id UUID NOT NULL,
    emoji VARCHAR(32) NOT NULL,
    created_at TIMESTAMP NOT NULL,
    updated_at TIMESTAMP NOT NULL
);
CREATE UNIQUE INDEX IF NOT EXISTS idx_comment_reactions_uniq ON core.comment_reactions(comment_id, user_id, emoji);
CREATE INDEX IF NOT EXISTS idx_comment_reactions_comment ON core.comment_reactions(comment_id);

CREATE TABLE IF NOT EXISTS core.issue_subscribers (
    id UUID PRIMARY KEY,
    issue_id UUID NOT NULL,
    user_id UUID NOT NULL,
    source VARCHAR(32) NOT NULL,
    created_at TIMESTAMP NOT NULL,
    updated_at TIMESTAMP NOT NULL
);
CREATE UNIQUE INDEX IF NOT EXISTS idx_issue_subscribers_uniq ON core.issue_subscribers(issue_id, user_id);
CREATE INDEX IF NOT EXISTS idx_issue_subscribers_issue ON core.issue_subscribers(issue_id);
CREATE INDEX IF NOT EXISTS idx_issue_subscribers_user ON core.issue_subscribers(user_id);
