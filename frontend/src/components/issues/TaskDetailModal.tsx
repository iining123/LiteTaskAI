/* eslint-disable react-refresh/only-export-components -- pure helpers are exported for unit tests */
import { useEffect, useRef, useState, type ChangeEvent, type KeyboardEvent, type ReactNode } from "react";
import {
  Button,
  DatePicker,
  Input,
  Modal,
  Select,
  Skeleton,
  message,
} from "antd";
import dayjs from "dayjs";
import type { TextAreaRef } from "antd/es/input/TextArea";
import {
  ArrowDownOutlined,
  ArrowRightOutlined,
  ArrowUpOutlined,
  CalendarOutlined,
  DeleteOutlined,
  ExclamationCircleOutlined,
  FlagOutlined,
  FolderOutlined,
  HistoryOutlined,
  MessageOutlined,
  RobotOutlined,
  SendOutlined,
  UserOutlined,
} from "@ant-design/icons";

import { useAiRequest } from "../../features/agent-system/useAiRequest";
import AiResult from "../../features/agent-system/components/AiResult";
import MarkdownAnswer from "../../features/agent-system/components/MarkdownAnswer";
import {
  createIssueComment,
  listIssueComments,
  type IssueComment,
} from "../../api/commentApi";
import {
  getIssueDetail,
  deleteIssue,
  updateIssue,
  updateIssueAssignees,
  updateIssueLabels,
  updateIssueState,
  type Issue,
  type IssueDetail,
  type IssueState,
} from "../../api/issueApi";
import { parseUtcDate } from "../../utils/dateTime";
import { getProjectDetail, listProjectMembers } from "../../api/projectApi";
import {
  getCurrentIdentity,
  getMyProfile,
  type CurrentIdentity,
  type UserProfile,
} from "../../api/userApi";
import {
  listIssueLabels,
  type IssueLabel,
} from "../../api/issueLabelApi";
import type { WorkspaceMember } from "../../api/workspaceApi";
import styles from "./TaskDetailModal.module.css";

/**
 * Task-detail modal: full issue view with editable title/description, status,
 * priority, due date, assignees, labels, comments with @-mentions, an activity
 * feed, AI summary generation (cached to localStorage), and issue deletion.
 */

type Priority = "LOW" | "MEDIUM" | "HIGH" | "URGENT";
type TaskStatus = "To Do" | "In Progress" | "In Review" | "Done";

type SelectedMention = {
  userId: string;
  displayName: string;
};

type MentionSearch = {
  start: number;
  end: number;
  query: string;
};

type TaskDetailModalProps = {
  issueId?: string | null;
  open: boolean;
  states: IssueState[];
  canUseAi?: boolean;
  onClose: () => void;
  onIssueDeleted?: (issueId: string) => void;
  onIssueUpdated?: (issue: IssueDetail, commentTotal: number) => void;
  onOpenBreakdown?: (issueId: string) => void;
};

const priorityOptions = [
  { value: "LOW", label: "Low" },
  { value: "MEDIUM", label: "Medium" },
  { value: "HIGH", label: "High" },
  { value: "URGENT", label: "Urgent" },
];

/** localStorage key under which an issue's cached AI summary is stored. */
export function taskSummaryStorageKey(issueId: string) {
  return `litetask:task-summary:${issueId}`;
}

/** Reads the cached AI summary for an issue, tolerant of storage failures. */
export function readCachedTaskSummary(issueId: string) {
  try {
    return window.localStorage.getItem(taskSummaryStorageKey(issueId)) ?? "";
  } catch (error) {
    console.warn("Failed to read cached task summary:", error);
    return "";
  }
}

/** Persists an AI summary for an issue, tolerant of storage failures. */
export function writeCachedTaskSummary(issueId: string, summary: string) {
  try {
    window.localStorage.setItem(taskSummaryStorageKey(issueId), summary);
  } catch (error) {
    console.warn("Failed to cache task summary:", error);
  }
}

/** Removes the cached AI summary for an issue, tolerant of storage failures. */
export function removeCachedTaskSummary(issueId: string) {
  try {
    window.localStorage.removeItem(taskSummaryStorageKey(issueId));
  } catch (error) {
    console.warn("Failed to remove cached task summary:", error);
  }
}

/** Maps an issue state category to the canonical board-column status name. */
export function statusFromIssue(issue: Issue): TaskStatus {
  switch (issue.state?.category) {
    case "STARTED":
      return "In Progress";
    case "COMPLETED":
      return "Done";
    case "CANCELLED":
      return "In Review";
    case "BACKLOG":
    default:
      return "To Do";
  }
}

function getStatusClass(status: TaskStatus) {
  switch (status) {
    case "To Do":
      return styles.statusTodo;
    case "In Progress":
      return styles.statusProgress;
    case "In Review":
      return styles.statusReview;
    case "Done":
      return styles.statusDone;
    default:
      return "";
  }
}

function getPriorityClass(priority: Priority) {
  switch (priority) {
    case "LOW":
      return styles.priorityLow;
    case "MEDIUM":
      return styles.priorityMedium;
    case "HIGH":
      return styles.priorityHigh;
    case "URGENT":
      return styles.priorityUrgent;
    default:
      return "";
  }
}

function getPriorityIcon(priority: Priority) {
  if (priority === "URGENT") return <ExclamationCircleOutlined />;
  if (priority === "HIGH") return <ArrowUpOutlined />;
  if (priority === "MEDIUM") return <ArrowRightOutlined />;
  return <ArrowDownOutlined />;
}

/** Human-readable priority label, falling back to the raw value. */
export function priorityLabel(priority: Priority) {
  return priorityOptions.find((option) => option.value === priority)?.label ?? priority;
}

function getAvatarClass(index: number) {
  const classes = [
    styles.avatarPurple,
    styles.avatarGreen,
    styles.avatarOrange,
    styles.avatarViolet,
  ];
  return classes[index % classes.length];
}

/** Derives a display initial (first letters of up to two words), falling back to `U`. */
export function initials(value?: string) {
  return (
    value
      ?.split(/[.\s@_-]+/)
      .filter(Boolean)
      .slice(0, 2)
      .map((part) => part[0]?.toUpperCase())
      .join("") || "U"
  );
}

/** Whether a string looks like a UUID (used to filter out raw id values masquerading as names). */
export function isUuidLike(value?: string) {
  return Boolean(
    value?.match(
      /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i
    )
  );
}

/**
 * Derives a translucent background tint from a hex colour (supports 3- and
 * 6-digit forms, appending `1f` alpha); falls back to a default lavender.
 */
export function labelBackground(color?: string) {
  if (!color) return "#ede9fe";

  const shortHex = color.match(/^#([0-9a-f]{3})$/i);
  if (shortHex) {
    const expanded = shortHex[1]
      .split("")
      .map((value) => value + value)
      .join("");
    return `#${expanded}1f`;
  }

  if (/^#[0-9a-f]{6}$/i.test(color)) return `${color}1f`;
  return "#ede9fe";
}

/** Formats a timezone-less UTC timestamp as `DD-MM-YYYY HH:mm`. */
export function formatDateTime(value?: string) {
  return value ? dayjs(parseUtcDate(value)).format("DD-MM-YYYY HH:mm") : "";
}

/** Escapes a string for safe inclusion in a RegExp literal. */
export function escapeRegExp(value: string) {
  return value.replace(/[.*+?^${}()|[\]\\]/g, "\\$&");
}

/**
 * Renders comment content, converting `@[Name](user:<uuid>)` mention tokens
 * into plain `@Name` text and highlighting mentions of the comment's users.
 */
export function renderCommentContent(comment: IssueComment): ReactNode {
  const normalizedContent = comment.content.replace(
    /@\[([^\]]+)\]\(user:[0-9a-f-]{36}\)/gi,
    "@$1"
  );
  const names = Array.from(
    new Set(
      (comment.mentions ?? [])
        .map((mention) => mention.displayName?.trim())
        .filter((name): name is string => Boolean(name))
    )
  ).sort((left, right) => right.length - left.length);

  if (!names.length) {
    return normalizedContent;
  }

  const mentionPattern = new RegExp(
    `(@(?:${names.map(escapeRegExp).join("|")}))`,
    "g"
  );

  return normalizedContent.split(mentionPattern).map((part, index) =>
    names.some((name) => part === `@${name}`) ? (
      <span className={styles.commentMention} key={`${part}-${index}`}>
        {part}
      </span>
    ) : (
      part
    )
  );
}

/** Formats an activity entry as readable text, e.g. `status: todo -> in progress`. */
export function activityText(activityType: string, oldValue?: string, newValue?: string) {
  const label = activityType.replaceAll("_", " ").toLowerCase();
  return oldValue || newValue
    ? `${label}: ${oldValue ?? "-"} -> ${newValue ?? "-"}`
    : label;
}

/**
 * Detects an in-progress `@mention` at the textarea cursor: returns the range
 * of the `@query` when the `@` is at word start and the query is short and
 * punctuation-free, otherwise `null`.
 */
export function findMentionSearchAt(
  value: string,
  cursor: number
): MentionSearch | null {
  const beforeCursor = value.slice(0, cursor);
  const atIndex = beforeCursor.lastIndexOf("@");
  if (atIndex < 0) return null;

  const characterBeforeAt = atIndex > 0 ? beforeCursor[atIndex - 1] : "";
  if (characterBeforeAt && !/\s|[([{]/.test(characterBeforeAt)) {
    return null;
  }

  const query = beforeCursor.slice(atIndex + 1);
  if (
    query.length > 50 ||
    query.includes("\n") ||
    /[()[\]{}:,;!?]/.test(query)
  ) {
    return null;
  }

  return { start: atIndex, end: cursor, query };
}

/** Modal that renders and edits a single issue's full detail. */
function TaskDetailModal({
  issueId,
  open,
  states,
  canUseAi = false,
  onClose,
  onIssueDeleted,
  onIssueUpdated,
  onOpenBreakdown,
}: TaskDetailModalProps) {
  const [detail, setDetail] = useState<IssueDetail | null>(null);
  const [comments, setComments] = useState<IssueComment[]>([]);
  const [commentTotal, setCommentTotal] = useState(0);
  const [commentValue, setCommentValue] = useState("");
  const [selectedMentions, setSelectedMentions] = useState<SelectedMention[]>([]);
  const [mentionSearch, setMentionSearch] = useState<MentionSearch | null>(null);
  const [activeMentionIndex, setActiveMentionIndex] = useState(0);
  const [loading, setLoading] = useState(false);
  const [updating, setUpdating] = useState(false);
  const [postingComment, setPostingComment] = useState(false);
  const [deleting, setDeleting] = useState(false);
  const summaryRun = useAiRequest(`${open}:${issueId ?? ""}`);
  const [aiSummary, setAiSummary] = useState("");
  const [projectName, setProjectName] = useState("");
  const [projectMembers, setProjectMembers] = useState<WorkspaceMember[]>([]);
  const [projectLabels, setProjectLabels] = useState<IssueLabel[]>([]);
  const [editingSummary, setEditingSummary] = useState(false);
  const [editingAssignees, setEditingAssignees] = useState(false);
  const [editingLabels, setEditingLabels] = useState(false);
  const [draftAssigneeIds, setDraftAssigneeIds] = useState<string[]>([]);
  const [draftLabelIds, setDraftLabelIds] = useState<string[]>([]);
  const [draftTitle, setDraftTitle] = useState("");
  const [draftDescription, setDraftDescription] = useState("");
  const [activeTab, setActiveTab] = useState<"comments" | "activity">(
    "comments"
  );
  const [currentUser, setCurrentUser] = useState<CurrentIdentity | null>(null);
  const [currentProfile, setCurrentProfile] = useState<UserProfile | null>(null);
  
  const onIssueUpdatedRef = useRef(onIssueUpdated);
  const commentInputRef = useRef<TextAreaRef>(null);

  useEffect(() => {
    onIssueUpdatedRef.current = onIssueUpdated;
  }, [onIssueUpdated]);

  useEffect(() => {
    if (!open || !issueId) return;

    let cancelled = false;

    const load = async () => {
      try {
        setLoading(true);
        const [nextDetail, commentPage, identity, profile] = await Promise.all([
          getIssueDetail(issueId),
          listIssueComments(issueId, { page: 1, size: 50 }),
          getCurrentIdentity(),
          getMyProfile(),
        ]);

        const [project, memberPage, labelList] = await Promise.all([
          getProjectDetail(nextDetail.projectId),
          listProjectMembers(nextDetail.projectId),
          listIssueLabels(nextDetail.projectId),
        ]);

        if (cancelled) return;
        setDetail(nextDetail);
        setComments(commentPage.items);
        setCommentTotal(commentPage.total);
        setCurrentUser(identity);
        setCurrentProfile(profile);
        setProjectName(project.name);
        setProjectMembers(memberPage.items ?? []);
        setProjectLabels(labelList);
        setAiSummary(readCachedTaskSummary(nextDetail.id));
        setDraftTitle(nextDetail.title);
        setDraftDescription(nextDetail.description ?? "");
        setDraftAssigneeIds(
          nextDetail.assignees?.map((assignee) => assignee.userId) ?? []
        );
        setDraftLabelIds(nextDetail.labels?.map((label) => label.id) ?? []);
        setEditingSummary(false);
        setEditingAssignees(false);
        setEditingLabels(false);
        onIssueUpdatedRef.current?.(nextDetail, commentPage.total);
      } catch (error) {
        console.error(error);
        message.error(
          error instanceof Error ? error.message : "Failed to load task detail."
        );
      } finally {
        if (!cancelled) setLoading(false);
      }
    };

    void load();
    return () => {
      cancelled = true;
    };
  }, [issueId, open]);

  const displayNameForUser = (user?: {
    userId?: string;
    displayName?: string;
  }) => {
    if (!user) return "User";

    const possibleUserId = user.userId || user.displayName;
    if (
      currentUser &&
      possibleUserId &&
      currentUser.userId.toLowerCase() === possibleUserId.toLowerCase()
    ) {
      return (
        currentProfile?.displayName ||
        currentUser.displayName ||
        currentUser.email ||
        "You"
      );
    }

    const cleanDisplayName = user.displayName?.trim();
    return cleanDisplayName && !isUuidLike(cleanDisplayName)
      ? cleanDisplayName
      : "User";
  };

  const displayNameForMember = (member?: {
    userId?: string;
    displayName?: string;
    email?: string;
  }) => {
    if (!member) return "User";

    const cleanDisplayName = member.displayName?.trim();
    if (cleanDisplayName && !isUuidLike(cleanDisplayName)) {
      return cleanDisplayName;
    }

    return member.email || member.userId || "User";
  };

  const assigneeOptions = (() => {
    const optionsByUserId = new Map<string, { value: string; label: string }>();

    projectMembers.forEach((member) => {
      optionsByUserId.set(member.userId, {
        value: member.userId,
        label: displayNameForMember(member),
      });
    });

    detail?.assignees?.forEach((assignee) => {
      if (!optionsByUserId.has(assignee.userId)) {
        optionsByUserId.set(assignee.userId, {
          value: assignee.userId,
          label: displayNameForUser(assignee),
        });
      }
    });

    return Array.from(optionsByUserId.values());
  })();

  const mentionOptions = projectMembers
    .filter((member) => member.userId !== currentUser?.userId)
    .map((member) => ({
      userId: member.userId,
      displayName: displayNameForMember(member),
      email: member.email,
    }))
    .filter((member) => {
      if (!mentionSearch) return false;
      const query = mentionSearch.query.trim().toLowerCase();
      return (
        !query ||
        member.displayName.toLowerCase().includes(query) ||
        member.email?.toLowerCase().includes(query)
      );
    })
    .slice(0, 8);

  const labelOptions = (() => {
    const optionsByLabelId = new Map<string, { value: string; label: string }>();

    projectLabels.forEach((label) => {
      optionsByLabelId.set(label.id, {
        value: label.id,
        label: label.name,
      });
    });

    detail?.labels?.forEach((label) => {
      if (!optionsByLabelId.has(label.id)) {
        optionsByLabelId.set(label.id, {
          value: label.id,
          label: label.name,
        });
      }
    });

    return Array.from(optionsByLabelId.values());
  })();

  const refresh = async () => {
    if (!issueId) return;
    const [nextDetail, commentPage] = await Promise.all([
      getIssueDetail(issueId),
      listIssueComments(issueId, { page: 1, size: 50 }),
    ]);
    setDetail(nextDetail);
    setComments(commentPage.items);
    setCommentTotal(commentPage.total);
    onIssueUpdatedRef.current?.(nextDetail, commentPage.total);
  };

  const updateTask = async (
    action: () => Promise<unknown>,
    successMessage: string
  ) => {
    try {
      setUpdating(true);
      await action();
      await refresh();
      message.success(successMessage);
      window.dispatchEvent(new Event("project-created"));
      return true;
    } catch (error) {
      console.error(error);
      message.error(
        error instanceof Error ? error.message : "Failed to update task."
      );
      return false;
    } finally {
      setUpdating(false);
    }
  };

  const startEditingSummary = () => {
    if (!detail) return;
    setDraftTitle(detail.title);
    setDraftDescription(detail.description ?? "");
    setEditingSummary(true);
  };

  const cancelEditingSummary = () => {
    if (detail) {
      setDraftTitle(detail.title);
      setDraftDescription(detail.description ?? "");
    }
    setEditingSummary(false);
  };

  const saveSummary = async () => {
    if (!detail) return;

    const title = draftTitle.trim();
    if (!title) {
      message.warning("Task title cannot be empty.");
      return;
    }

    const saved = await updateTask(
      () =>
        updateIssue(detail.id, {
          title,
          description: draftDescription.trim(),
        }),
      "Task details updated."
    );

    if (saved) setEditingSummary(false);
  };

  const confirmDelete = () => {
    if (!detail) return;

    Modal.confirm({
      title: "Delete this task?",
      content: `“${detail.title}” will be permanently deleted.`,
      okText: "Delete",
      okType: "danger",
      cancelText: "Cancel",
      onOk: async () => {
        try {
          setDeleting(true);
          await deleteIssue(detail.id);
          removeCachedTaskSummary(detail.id);
          message.success("Task deleted.");
          onIssueDeleted?.(detail.id);
          onClose();
          window.dispatchEvent(new Event("project-created"));
        } catch (error) {
          console.error(error);
          message.error(
            error instanceof Error ? error.message : "Failed to delete task."
          );
          throw error;
        } finally {
          setDeleting(false);
        }
      },
    });
  };

  const postComment = async () => {
    const content = commentValue.trim();
    if (!issueId || !content) return;

    try {
      setPostingComment(true);
      const mentionedUserIds = selectedMentions
        .filter((mention) => content.includes(`@${mention.displayName}`))
        .map((mention) => mention.userId);
      await createIssueComment(issueId, { content, mentionedUserIds });
      setCommentValue("");
      setSelectedMentions([]);
      setMentionSearch(null);
      await refresh();
    } catch (error) {
      console.error(error);
      message.error(
        error instanceof Error ? error.message : "Failed to add comment."
      );
    } finally {
      setPostingComment(false);
    }
  };

  const handleCommentChange = (event: ChangeEvent<HTMLTextAreaElement>) => {
    const value = event.target.value;
    const cursor = event.target.selectionStart ?? value.length;
    const nextMentionSearch = findMentionSearchAt(value, cursor);
    const searchBelongsToCompletedMention =
      nextMentionSearch &&
      selectedMentions.some((mention) =>
        value
          .slice(nextMentionSearch.start, nextMentionSearch.end)
          .startsWith(`@${mention.displayName} `)
      );

    setCommentValue(value);
    setSelectedMentions((current) =>
      current.filter((mention) => value.includes(`@${mention.displayName}`))
    );
    setMentionSearch(searchBelongsToCompletedMention ? null : nextMentionSearch);
    setActiveMentionIndex(0);
  };

  const selectMention = (member: (typeof mentionOptions)[number]) => {
    if (!mentionSearch) return;

    const insertedText = `@${member.displayName} `;
    const nextValue =
      commentValue.slice(0, mentionSearch.start) +
      insertedText +
      commentValue.slice(mentionSearch.end);
    const nextCursor = mentionSearch.start + insertedText.length;

    setCommentValue(nextValue);
    setSelectedMentions((current) => [
      ...current.filter((mention) => mention.userId !== member.userId),
      { userId: member.userId, displayName: member.displayName },
    ]);
    setMentionSearch(null);
    setActiveMentionIndex(0);

    requestAnimationFrame(() => {
      const textarea = commentInputRef.current?.resizableTextArea?.textArea;
      textarea?.focus();
      textarea?.setSelectionRange(nextCursor, nextCursor);
    });
  };

  const handleCommentKeyDown = (event: KeyboardEvent<HTMLTextAreaElement>) => {
    if (mentionSearch && mentionOptions.length) {
      if (event.key === "ArrowDown") {
        event.preventDefault();
        setActiveMentionIndex((current) => (current + 1) % mentionOptions.length);
        return;
      }
      if (event.key === "ArrowUp") {
        event.preventDefault();
        setActiveMentionIndex(
          (current) => (current - 1 + mentionOptions.length) % mentionOptions.length
        );
        return;
      }
      if (event.key === "Enter" || event.key === "Tab") {
        event.preventDefault();
        selectMention(mentionOptions[activeMentionIndex] ?? mentionOptions[0]);
        return;
      }
    }

    if (event.key === "Escape" && mentionSearch) {
      event.preventDefault();
      setMentionSearch(null);
      return;
    }

    if (event.key === "Enter" && !event.shiftKey) {
      event.preventDefault();
      void postComment();
    }
  };

  const generateSummary = async () => {
    if (!detail || summaryRun.pending) return;
    // Supplement the existing message with loaded context without changing request fields.
    // Reuse the original manager guidance inside the bounded Progress message.
    const managerNextStepsInstruction = `
Please include a final section titled "Manager next steps".
In 2-3 concise sentences, recommend what the project manager should do next.
Focus on ownership, blockers, timeline, or clarification.
`.trim();
    const instruction = `Summarize this task, its progress, decisions, blockers and discussion.\n${managerNextStepsInstruction}`;
    const context = [
      `Task: ${detail.title}`,
      `Description: ${(detail.description ?? "").slice(0, 1200)}`,
      "Discussion:",
      ...comments.map((comment) => `${displayNameForUser(comment.author)}: ${comment.content}`),
    ].join("\n");
    // Keep the instruction intact and bound the complete message to the API limit.
    const result = await summaryRun.start({ projectId: detail.projectId, taskId: detail.id, agentId: "progress",
      message: `${instruction}\n\n${context.slice(0, 4000 - instruction.length - 2)}` });
    if (result?.answer) {
      setAiSummary(result.answer);
      writeCachedTaskSummary(detail.id, result.answer);
    }
  };

  const retrySummary = async () => {
    const result = await summaryRun.retry();
    if (detail && result?.answer) {
      setAiSummary(result.answer);
      writeCachedTaskSummary(detail.id, result.answer);
    }
  };

  const startEditingAssignees = () => {
    setDraftAssigneeIds(
      detail?.assignees?.map((assignee) => assignee.userId) ?? []
    );
    setEditingAssignees(true);
  };

  const cancelEditingAssignees = () => {
    setDraftAssigneeIds(
      detail?.assignees?.map((assignee) => assignee.userId) ?? []
    );
    setEditingAssignees(false);
  };

  const saveAssignees = async () => {
    if (!detail) return;

    const saved = await updateTask(
      () => updateIssueAssignees(detail.id, draftAssigneeIds),
      "Task assignees updated."
    );

    if (saved) {
      setEditingAssignees(false);
    }
  };

  const startEditingLabels = () => {
    setDraftLabelIds(detail?.labels?.map((label) => label.id) ?? []);
    setEditingLabels(true);
  };

  const cancelEditingLabels = () => {
    setDraftLabelIds(detail?.labels?.map((label) => label.id) ?? []);
    setEditingLabels(false);
  };

  const saveLabels = async () => {
    if (!detail) return;

    const saved = await updateTask(
      () => updateIssueLabels(detail.id, draftLabelIds),
      "Task labels updated."
    );

    if (saved) {
      setEditingLabels(false);
    }
  };

  const checkAiPermission = () => {
    if (canUseAi) {
      return true;
    }

    message.warning("Only managers can use this feature.");
    return false;
  };

  const status = detail ? statusFromIssue(detail) : "To Do";
  const priority = (detail?.priority as Priority) ?? "MEDIUM";

  return (
    <Modal
      centered
      className={styles.detailModal}
      footer={null}
      onCancel={onClose}
      open={open}
      width={1080}
    >
      {loading || !detail ? (
        <Skeleton active paragraph={{ rows: 10 }} />
      ) : (
        <div className={styles.detailPanel}>
          <main className={styles.mainColumn}>
            <div className={styles.detailTop}>
              <span className={`${styles.statusBadge} ${getStatusClass(status)}`}>
                {detail.state?.name ?? status}
              </span>
              <div className={styles.topActions}>
                <Button
                  className={styles.deleteButton}
                  icon={<DeleteOutlined />}
                  loading={deleting}
                  onClick={confirmDelete}
                  size="small"
                >
                  Delete
                </Button>
              </div>
            </div>

            <div className={styles.detailBody}>
              <div className={styles.editableSummary}>
                {editingSummary ? (
                  <>
                    <Input
                      className={styles.titleInput}
                      onChange={(event) => setDraftTitle(event.target.value)}
                      value={draftTitle}
                    />
                    <Input.TextArea
                      className={styles.descriptionInput}
                      onChange={(event) => setDraftDescription(event.target.value)}
                      rows={3}
                      value={draftDescription}
                    />
                    <div className={styles.summaryActions}>
                      <Button onClick={cancelEditingSummary}>Cancel</Button>
                      <Button loading={updating} onClick={() => void saveSummary()} type="primary">
                        Save
                      </Button>
                    </div>
                  </>
                ) : (
                  <>
                    <button className={styles.editableTitle} onClick={startEditingSummary} type="button">
                      {detail.title}
                    </button>
                    <button className={styles.editableDescription} onClick={startEditingSummary} type="button">
                      {detail.description || "No description."}
                    </button>
                  </>
                )}
              </div>

              <div className={styles.labelSection}>
                <div className={styles.labelDisplayRow}>
                  <div className={styles.detailTags}>
                    {detail.labels?.length ? (
                      detail.labels.map((label) => (
                        <span
                          key={label.id}
                          style={{
                            backgroundColor: labelBackground(label.color),
                            borderColor: label.color || "#d9d7ff",
                            color: label.color || "#635bff",
                          }}
                        >
                          {label.name}
                        </span>
                      ))
                    ) : (
                      <span className={styles.emptyLabel}>No labels</span>
                    )}
                  </div>

                  {!editingLabels ? (
                    <Button
                      className={styles.inlineEditButton}
                      onClick={startEditingLabels}
                      size="small"
                      type="text"
                    >
                      Edit label
                    </Button>
                  ) : null}
                </div>

                {editingLabels ? (
                  <div className={styles.labelEditor}>
                    <Select
                      className={`${styles.detailControl} ${styles.detailLabelSelect}`}
                      disabled={updating}
                      mode="multiple"
                      optionFilterProp="label"
                      options={labelOptions}
                      placeholder={
                        projectLabels.length
                          ? "Select labels"
                          : "No labels configured for this project"
                      }
                      value={draftLabelIds}
                      onChange={setDraftLabelIds}
                    />
                    <div className={styles.inlineEditorActions}>
                      <Button onClick={cancelEditingLabels} size="small">
                        Cancel
                      </Button>
                      <Button
                        loading={updating}
                        onClick={() => void saveLabels()}
                        size="small"
                        type="primary"
                      >
                        Save
                      </Button>
                    </div>
                  </div>
                ) : null}
              </div>

              <div className={styles.detailTabs}>
              <div className={styles.detailTabNav} role="tablist">
                <button
                  aria-selected={activeTab === "comments"}
                  className={
                    activeTab === "comments" ? styles.activeDetailTab : ""
                  }
                  onClick={() => setActiveTab("comments")}
                  role="tab"
                  type="button"
                >
                  <MessageOutlined /> Comments <span>{commentTotal}</span>
                </button>
                <button
                  aria-selected={activeTab === "activity"}
                  className={
                    activeTab === "activity" ? styles.activeDetailTab : ""
                  }
                  onClick={() => setActiveTab("activity")}
                  role="tab"
                  type="button"
                >
                  <HistoryOutlined /> Activity <span>{detail.activities?.length ?? 0}</span>
                </button>
              </div>

              <div className={styles.commentList} role="tabpanel">
                {activeTab === "comments" ? (
                  comments.length ? (
                    comments.map((comment, index) => (
                      <article className={styles.commentItem} key={comment.id}>
                        <span
                          className={`${styles.avatar} ${getAvatarClass(index)}`}
                        >
                          {initials(displayNameForUser(comment.author))}
                        </span>
                        <div>
                          <strong>{displayNameForUser(comment.author)}</strong>
                          <small>{formatDateTime(comment.createdAt)}</small>
                          <p>{renderCommentContent(comment)}</p>
                        </div>
                      </article>
                    ))
                  ) : (
                    <p className={styles.muted}>No comments yet.</p>
                  )
                ) : detail.activities?.length ? (
                  detail.activities.map((activity, index) => (
                    <article className={styles.commentItem} key={activity.id}>
                      <span
                        className={`${styles.avatar} ${getAvatarClass(index)}`}
                      >
                        {initials(displayNameForUser(activity.actor))}
                      </span>
                      <div>
                        <strong>{displayNameForUser(activity.actor)}</strong>
                        <small>{formatDateTime(activity.createdAt)}</small>
                        <p>
                          {activityText(
                            activity.activityType,
                            activity.oldValue,
                            activity.newValue
                          )}
                        </p>
                      </div>
                    </article>
                  ))
                ) : (
                  <p className={styles.muted}>No activity yet.</p>
                )}
              </div>
              <div className={styles.commentComposer}>
                <span className={`${styles.avatar} ${styles.avatarPurple}`}>
                  {initials(currentProfile?.displayName || currentUser?.displayName || currentUser?.email)}
                </span>
                <div className={styles.mentionInputWrap}>
                  <Input.TextArea
                    aria-autocomplete="list"
                    aria-controls={
                      mentionSearch && mentionOptions.length
                        ? "comment-mention-options"
                        : undefined
                    }
                    aria-expanded={Boolean(mentionSearch && mentionOptions.length)}
                    autoSize={{ minRows: 1, maxRows: 4 }}
                    onBlur={() => setMentionSearch(null)}
                    onChange={handleCommentChange}
                    onKeyDown={handleCommentKeyDown}
                    placeholder="Write a comment… Type @ to mention someone"
                    ref={commentInputRef}
                    value={commentValue}
                  />
                  {mentionSearch ? (
                    <div
                      className={styles.mentionMenu}
                      id="comment-mention-options"
                      role="listbox"
                    >
                      {mentionOptions.length ? (
                        mentionOptions.map((member, index) => (
                          <button
                            aria-selected={index === activeMentionIndex}
                            className={
                              index === activeMentionIndex
                                ? styles.activeMentionOption
                                : ""
                            }
                            key={member.userId}
                            onMouseDown={(event) => {
                              event.preventDefault();
                              selectMention(member);
                            }}
                            role="option"
                            type="button"
                          >
                            <span
                              className={`${styles.avatar} ${getAvatarClass(index)}`}
                            >
                              {initials(member.displayName)}
                            </span>
                            <span>
                              <strong>{member.displayName}</strong>
                              {member.email ? <small>{member.email}</small> : null}
                            </span>
                          </button>
                        ))
                      ) : (
                        <p className={styles.noMentionMatches}>
                          No matching project members
                        </p>
                      )}
                    </div>
                  ) : null}
                </div>
                <Button icon={<SendOutlined />} loading={postingComment} onClick={() => void postComment()} type="text" />
              </div>
            </div>

              <section className={styles.aiSummaryCard}>
                <div className={styles.aiSummaryTitle}>
                  <RobotOutlined />
                  <strong>AI Task Summary</strong>
                </div>
                {summaryRun.view.status !== "IDLE" ? (
                  <AiResult view={summaryRun.view} pending={summaryRun.pending} projectId={detail?.projectId}
                    loadedTasks={detail ? [detail] : []}
                    onRetry={summaryRun.canRetry ? () => void retrySummary() : undefined} />
                ) : aiSummary ? (
                  <MarkdownAnswer>{aiSummary}</MarkdownAnswer>
                ) : (
                  <p>Summarize the task description and discussion into clear progress, decisions, and next steps.</p>
                )}
                <div className={styles.aiSummaryActions}>
                  <Button
                    icon={<RobotOutlined />}
                    loading={summaryRun.pending}
                    disabled={summaryRun.pending}
                    onClick={() => {
                      if (checkAiPermission()) {
                        void generateSummary();
                      }
                    }}
                    type="primary"
                  >
                    {aiSummary ? "Regenerate Summary" : "Summarize Task"}
                  </Button>

                  {onOpenBreakdown ? (
                    <Button
                      icon={<ArrowRightOutlined />}
                      onClick={() => {
                        if (checkAiPermission()) {
                          onOpenBreakdown(detail.id);
                        }
                      }}
                    >
                      Break Down Task
                    </Button>
                  ) : null}
                </div>
              </section>
            </div>
          </main>

          <aside className={styles.propertiesSidebar}>
            <h3>PROPERTIES</h3>

            <section className={styles.propertyCard}>
              <small><FolderOutlined /> PROJECT</small>
              <div className={styles.projectValue}><span />{projectName || "Project"}</div>
            </section>

            <section className={styles.propertyCard}>
              <small><HistoryOutlined /> STATUS</small>
              <Select
                className={`${styles.detailControl} ${styles.statusSelect} ${getStatusClass(status)}`}
                disabled={updating || states.length === 0}
                options={states.map((state) => ({ value: state.id, label: state.name }))}
                value={detail.state?.id}
                variant="borderless"
                onChange={(stateId) => void updateTask(
                  () => updateIssueState(detail.id, stateId),
                  "Task status updated."
                )}
              />
            </section>

            <section className={styles.propertyCard}>
              <small><FlagOutlined /> PRIORITY</small>
              <Select
                className={`${styles.detailControl} ${styles.prioritySelect} ${getPriorityClass(priority)}`}
                disabled={updating}
                options={priorityOptions}
                value={priority}
                variant="borderless"
                onChange={(nextPriority: Priority) => void updateTask(
                  () => updateIssue(detail.id, { priority: nextPriority }),
                  "Task priority updated."
                )}
                optionRender={(option) => (
                  <span className={styles.optionWithIcon}>{getPriorityIcon(option.value as Priority)}{option.label}</span>
                )}
                labelRender={({ value }) => (
                  <span className={styles.optionWithIcon}>{getPriorityIcon(value as Priority)}{priorityLabel(value as Priority)}</span>
                )}
              />
            </section>

            <section className={styles.propertyCard}>
              <small><CalendarOutlined /> DUE DATE</small>
              <DatePicker
                allowClear
                className={`${styles.detailControl} ${styles.detailDatePicker}`}
                disabled={updating}
                format="DD MMM YYYY"
                placeholder="No date"
                value={detail.dueDate ? dayjs(detail.dueDate) : null}
                variant="borderless"
                onChange={(date) => void updateTask(
                  () => updateIssue(detail.id, { dueDate: date ? date.format("YYYY-MM-DD") : null }),
                  "Task due date updated."
                )}
              />
            </section>

            <section className={styles.propertyCard}>
              <div className={styles.propertyHeading}>
                <small><UserOutlined /> ASSIGNEES</small>
                {!editingAssignees ? (
                  <Button
                    className={styles.propertyEditButton}
                    onClick={startEditingAssignees}
                    size="small"
                    type="text"
                  >
                    Edit
                  </Button>
                ) : null}
              </div>

              {!editingAssignees ? (
                <div className={styles.detailAssignees}>
                  {detail.assignees?.length ? detail.assignees.map((assignee, index) => (
                    <span key={assignee.userId}>
                      <span className={`${styles.avatar} ${getAvatarClass(index)}`}>
                        {initials(displayNameForUser(assignee))}
                      </span>
                      {displayNameForUser(assignee)}
                    </span>
                  )) : <span className={styles.unassigned}>None</span>}
                </div>
              ) : (
                <div className={styles.assigneeEditor}>
                  <Select
                    className={`${styles.detailControl} ${styles.detailAssigneeSelect}`}
                    disabled={updating}
                    mode="multiple"
                    optionFilterProp="label"
                    options={assigneeOptions}
                    placeholder="No assignees"
                    value={draftAssigneeIds}
                    onChange={setDraftAssigneeIds}
                  />
                  <div className={styles.assigneeEditorActions}>
                    <Button onClick={cancelEditingAssignees} size="small">
                      Cancel
                    </Button>
                    <Button
                      loading={updating}
                      onClick={() => void saveAssignees()}
                      size="small"
                      type="primary"
                    >
                      Save
                    </Button>
                  </div>
                </div>
              )}
            </section>
          </aside>
        </div>
      )}
    </Modal>
  );
}

export default TaskDetailModal;
