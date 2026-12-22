import { renderToStaticMarkup } from "react-dom/server";
import { beforeEach, describe, expect, it } from "vitest";

import type { IssueComment } from "../../api/commentApi";
import {
  activityText,
  escapeRegExp,
  findMentionSearchAt,
  formatDateTime,
  initials,
  isUuidLike,
  labelBackground,
  priorityLabel,
  readCachedTaskSummary,
  removeCachedTaskSummary,
  renderCommentContent,
  statusFromIssue,
  taskSummaryStorageKey,
  writeCachedTaskSummary,
} from "./TaskDetailModal";

function comment(overrides: Partial<IssueComment>): IssueComment {
  return {
    id: "c-1",
    content: "",
    mentions: [],
    ...overrides,
  } as IssueComment;
}

describe("statusFromIssue", () => {
  it("maps state categories to display statuses", () => {
    const issueWithCategory = (category: string) =>
      ({ state: { category } }) as never;

    expect(statusFromIssue(issueWithCategory("STARTED"))).toBe("In Progress");
    expect(statusFromIssue(issueWithCategory("COMPLETED"))).toBe("Done");
    expect(statusFromIssue(issueWithCategory("CANCELLED"))).toBe("In Review");
    expect(statusFromIssue(issueWithCategory("BACKLOG"))).toBe("To Do");
  });
});

describe("priorityLabel", () => {
  it("labels each supported priority", () => {
    expect(priorityLabel("LOW")).toBe("Low");
    expect(priorityLabel("MEDIUM")).toBe("Medium");
    expect(priorityLabel("HIGH")).toBe("High");
    expect(priorityLabel("URGENT")).toBe("Urgent");
  });

  it("passes through unknown values", () => {
    expect(priorityLabel("WEIRD" as never)).toBe("WEIRD");
  });
});

describe("initials", () => {
  it("builds a monogram from a name", () => {
    expect(initials("John Doe")).toBe("JD");
  });

  it("falls back to U for empty values", () => {
    expect(initials("")).toBe("U");
    expect(initials(undefined)).toBe("U");
  });
});

describe("isUuidLike", () => {
  it("detects uuid-shaped strings", () => {
    expect(isUuidLike("11111111-1111-1111-1111-111111111111")).toBe(true);
  });

  it("rejects ordinary names and empty values", () => {
    expect(isUuidLike("Alice")).toBe(false);
    expect(isUuidLike(undefined)).toBe(false);
  });
});

describe("labelBackground", () => {
  it("appends an alpha tint to a 6-digit hex color", () => {
    expect(labelBackground("#aabbcc")).toBe("#aabbcc1f");
  });

  it("expands a 3-digit hex color before tinting", () => {
    expect(labelBackground("#abc")).toBe("#aabbcc1f");
  });

  it("falls back to a default tint for missing or invalid colors", () => {
    expect(labelBackground(undefined)).toBe("#ede9fe");
    expect(labelBackground("green")).toBe("#ede9fe");
  });
});

describe("formatDateTime", () => {
  it("formats UTC timestamps in the viewer's time zone as DD-MM-YYYY HH:mm", () => {
    // Express the same local wall-clock time as UTC in both supported input formats.
    const timestamp = new Date(2026, 2, 5, 10, 30).toISOString();
    expect(formatDateTime(timestamp)).toBe("05-03-2026 10:30");
    expect(formatDateTime(timestamp.slice(0, -1))).toBe("05-03-2026 10:30");
  });

  it("returns an empty string when absent", () => {
    expect(formatDateTime(undefined)).toBe("");
    expect(formatDateTime("")).toBe("");
  });
});

describe("escapeRegExp", () => {
  it("escapes regex metacharacters", () => {
    expect(escapeRegExp("a.b*c")).toBe("a\\.b\\*c");
    expect(escapeRegExp("(group)")).toBe("\\(group\\)");
  });
});

describe("renderCommentContent", () => {
  it("renders plain content unchanged when there are no mentions", () => {
    expect(renderCommentContent(comment({ content: "Just a note" }))).toBe(
      "Just a note"
    );
  });

  it("normalizes mention tokens even without mention metadata", () => {
    const content =
      "@[Alice](user:11111111-1111-1111-1111-111111111111) hello";
    expect(renderCommentContent(comment({ content, mentions: [] }))).toBe(
      "@Alice hello"
    );
  });

  it("highlights mentioned members as spans", () => {
    const content =
      "Hey @[Alice](user:11111111-1111-1111-1111-111111111111), please fix @[Bob](user:22222222-2222-2222-2222-222222222222)";
    const markup = renderToStaticMarkup(
      renderCommentContent(
        comment({
          content,
          mentions: [
            {
              userId: "11111111-1111-1111-1111-111111111111",
              displayName: "Alice",
            },
            {
              userId: "22222222-2222-2222-2222-222222222222",
              displayName: "Bob",
            },
          ],
        })
      )
    );

    expect(markup).toContain("@Alice");
    expect(markup).toContain("@Bob");
    expect(markup.match(/<span/g) ?? []).toHaveLength(2);
  });
});

describe("activityText", () => {
  it("shows the value transition when values change", () => {
    expect(activityText("STATE_CHANGED", "todo", "done")).toBe(
      "state changed: todo -> done"
    );
  });

  it("uses a dash for the missing side of a transition", () => {
    expect(activityText("ASSIGNED", undefined, "Alice")).toBe(
      "assigned: - -> Alice"
    );
  });

  it("renders just the label when there is no change", () => {
    expect(activityText("COMMENT_ADDED")).toBe("comment added");
  });
});

describe("findMentionSearchAt", () => {
  it("detects an in-progress mention at word start", () => {
    expect(findMentionSearchAt("Hello @Ali", 10)).toEqual({
      start: 6,
      end: 10,
      query: "Ali",
    });
  });

  it("returns null when there is no @", () => {
    expect(findMentionSearchAt("no mention here", 16)).toBeNull();
  });

  it("ignores @ that is not at a word start", () => {
    expect(findMentionSearchAt("email@example.com", 17)).toBeNull();
  });

  it("ignores queries containing punctuation", () => {
    expect(findMentionSearchAt("hi @al!", 7)).toBeNull();
  });

  it("ignores queries longer than 50 characters", () => {
    const value = `@${"a".repeat(51)}`;
    expect(findMentionSearchAt(value, value.length)).toBeNull();
  });
});

describe("task summary cache", () => {
  beforeEach(() => {
    localStorage.clear();
  });

  it("stores and retrieves summaries under a per-issue key", () => {
    const key = taskSummaryStorageKey("issue-1");
    expect(key).toBe("litetask:task-summary:issue-1");

    expect(readCachedTaskSummary("issue-1")).toBe("");

    writeCachedTaskSummary("issue-1", "A great summary");
    expect(readCachedTaskSummary("issue-1")).toBe("A great summary");
  });

  it("removes cached summaries", () => {
    writeCachedTaskSummary("issue-2", "summary");
    removeCachedTaskSummary("issue-2");
    expect(readCachedTaskSummary("issue-2")).toBe("");
  });

  it("keeps separate cache entries per issue", () => {
    writeCachedTaskSummary("issue-a", "for A");
    writeCachedTaskSummary("issue-b", "for B");
    expect(readCachedTaskSummary("issue-a")).toBe("for A");
    expect(readCachedTaskSummary("issue-b")).toBe("for B");
  });
});
