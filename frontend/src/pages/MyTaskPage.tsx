/* eslint-disable react-refresh/only-export-components -- pure helpers are exported for unit tests */
import { useCallback, useEffect, useMemo, useState } from "react";
import { DatePicker, Select, Skeleton, message } from "antd";
import dayjs from "dayjs";
import {
  ArrowDownOutlined,
  ArrowRightOutlined,
  ArrowUpOutlined,
  ExclamationCircleOutlined,
  MessageOutlined,
} from "@ant-design/icons";

import {
  listProjectIssueStates,
  listProjectIssues,
  updateIssue,
  updateIssueState,
  type Issue,
  type IssueDetail,
  type IssueState,
} from "../api/issueApi";
import { listWorkspaceProjects, type Project } from "../api/projectApi";
import {
  getCurrentIdentity,
  getMyProfile,
  type CurrentIdentity,
  type UserProfile,
} from "../api/userApi";
import { listWorkspaces, type Workspace } from "../api/workspaceApi";
import TaskBreakdownModal from "../components/issues/TaskBreakdownModal";
import TaskDetailModal from "../components/issues/TaskDetailModal";
import { API_ORIGIN } from "../config/api";
import styles from "./MyTaskPage.module.css";

/**
 * "My Tasks" page: every issue assigned to the current user across all
 * workspaces, with inline status/priority/due-date editing.
 */

type TaskStatus = "To Do" | "In Progress" | "In Review" | "Done";
type Priority = "LOW" | "MEDIUM" | "HIGH" | "URGENT";

type Task = {
  id: string;
  title: string;
  issueKey?: string;
  tags: string[];
  state?: Issue["state"];
  status: TaskStatus;
  priority: Priority;
  assignees: Array<{
    userId: string;
    displayName?: string;
    avatarUrl?: string;
  }>;
  dueDate?: string;
  comments: number;
  projectId: string;
  projectName: string;
  projectRole?: string;
  workspaceName: string;
  workspaceRole?: string;
  states: IssueState[];
};

const priorityOptions = [
  { value: "LOW", label: "Low" },
  { value: "MEDIUM", label: "Medium" },
  { value: "HIGH", label: "High" },
  { value: "URGENT", label: "Urgent" },
];

const apiOrigin = API_ORIGIN;

/** Whether the given roles allow AI-assisted features (create/breakdown). */
export function canUseAiFeatures(projectRole?: string, workspaceRole?: string) {
  return (
    projectRole === "PROJECT_ADMIN" ||
    workspaceRole === "OWNER" ||
    workspaceRole === "ADMIN"
  );
}

/** Maps a backend issue-state category onto the display status label. */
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

/** Human-readable label for a priority value. */
export function priorityLabel(priority: Priority) {
  return priorityOptions.find((option) => option.value === priority)?.label ?? priority;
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
  if (priority === "URGENT") {
    return <ExclamationCircleOutlined />;
  }

  if (priority === "HIGH") {
    return <ArrowUpOutlined />;
  }

  if (priority === "MEDIUM") {
    return <ArrowRightOutlined />;
  }

  return <ArrowDownOutlined />;
}

function getAvatarClass(index: number) {
  const avatarClasses = [
    styles.avatarPurple,
    styles.avatarGreen,
    styles.avatarOrange,
    styles.avatarViolet,
  ];

  return avatarClasses[index % avatarClasses.length];
}

/** Builds a 1–2 letter avatar monogram from a name/email, or "U" as a fallback. */
export function initials(value?: string) {
  if (!value) {
    return "U";
  }

  return value
    .split(/[.\s@_-]+/)
    .filter(Boolean)
    .slice(0, 2)
    .map((part) => part[0]?.toUpperCase())
    .join("") || "U";
}

/** Whether a value looks like a UUID (used to hide raw ids from display names). */
export function isUuidLike(value?: string) {
  return Boolean(
    value?.match(
      /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i
    )
  );
}

/** Resolves a relative avatar path against the API origin. */
export function avatarSrc(value?: string) {
  if (!value) {
    return undefined;
  }

  if (value.startsWith("http")) {
    return value;
  }

  return new URL(value, apiOrigin).toString();
}

/** Matches the date picker's English month display, or "No date" when absent. */
export function formatDueDate(value?: string) {
  if (!value) {
    return "No date";
  }

  return dayjs(value).locale("en").format("DD MMM YYYY");
}

/** Whether a due date is earlier than the start of today. */
export function isOverdue(value?: string) {
  if (!value) {
    return false;
  }

  const today = new Date();
  today.setHours(0, 0, 0, 0);
  return new Date(value) < today;
}

/** Maps an issue plus its project/workspace/state context into the page's Task shape. */
export function toTask(
  issue: Issue,
  project: Project,
  workspace: Workspace,
  states: IssueState[]
): Task {
  return {
    id: issue.id,
    title: issue.title,
    issueKey: issue.issueKey,
    tags: issue.labels?.map((label) => label.name) ?? [],
    state: issue.state,
    status: statusFromIssue(issue),
    priority: issue.priority ?? "MEDIUM",
    assignees: issue.assignees ?? [],
    dueDate: issue.dueDate,
    comments: issue.commentCount ?? 0,
    projectId: project.id,
    projectName: project.name,
    projectRole: project.currentUserRole,
    workspaceName: workspace.name,
    workspaceRole: workspace.currentUserRole ?? workspace.role,
    states,
  };
}

function MyTaskPage() {
  const [tasks, setTasks] = useState<Task[]>([]);
  const [loading, setLoading] = useState(true);
  const [updatingTaskIds, setUpdatingTaskIds] = useState<Set<string>>(
    () => new Set()
  );
  const [detailOpen, setDetailOpen] = useState(false);
  const [selectedTask, setSelectedTask] = useState<Task | null>(null);
  const [breakdownIssueId, setBreakdownIssueId] = useState<string | null>(null);
  const [currentUser, setCurrentUser] = useState<CurrentIdentity | null>(null);
  const [currentProfile, setCurrentProfile] = useState<UserProfile | null>(
    null
  );

  const markUpdating = (taskId: string, updating: boolean) => {
    setUpdatingTaskIds((current) => {
      const next = new Set(current);
      if (updating) {
        next.add(taskId);
      } else {
        next.delete(taskId);
      }
      return next;
    });
  };

  const loadTasks = useCallback(async () => {
    try {
      setLoading(true);
      const [me, profile, workspacePage] = await Promise.all([
        getCurrentIdentity(),
        getMyProfile(),
        listWorkspaces({ page: 1, size: 50 }),
      ]);
      setCurrentUser(me);
      setCurrentProfile(profile);

      const workspaceTasks = await Promise.all(
        workspacePage.items.map(async (workspace) => {
          const projectPage = await listWorkspaceProjects(workspace.id);
          const projectTasks = await Promise.all(
            projectPage.items.map(async (project) => {
              const [issuePage, states] = await Promise.all([
                listProjectIssues(project.id, {
                  page: 1,
                  size: 100,
                  assigneeId: me.userId,
                }),
                listProjectIssueStates(project.id),
              ]);

              return issuePage.items.map((issue) =>
                toTask(issue, project, workspace, states)
              );
            })
          );

          return projectTasks.flat();
        })
      );

      setTasks(
        workspaceTasks
          .flat()
          .sort((a, b) => (a.dueDate ?? "").localeCompare(b.dueDate ?? ""))
      );
    } catch (error) {
      console.error(error);
      message.error(
        error instanceof Error ? error.message : "Failed to load my tasks."
      );
    } finally {
      setLoading(false);
    }
  }, []);

  useEffect(() => {
    void loadTasks();
  }, [loadTasks]);

  const updateTask = async (
    taskId: string,
    action: () => Promise<unknown>,
    successMessage: string
  ) => {
    try {
      markUpdating(taskId, true);
      await action();
      message.success(successMessage);
      await loadTasks();
      window.dispatchEvent(new Event("project-created"));
    } catch (error) {
      console.error(error);
      message.error(
        error instanceof Error ? error.message : "Failed to update task."
      );
    } finally {
      markUpdating(taskId, false);
    }
  };

  const displayNameForUser = (user?: {
    userId?: string;
    displayName?: string;
  }) => {
    if (!user) {
      return "User";
    }

    const cleanDisplayName = user.displayName?.trim();
    const me = currentUser;
    const profile = currentProfile;

    if (cleanDisplayName && !isUuidLike(cleanDisplayName)) {
      return cleanDisplayName;
    }

    const possibleUserId = user.userId || cleanDisplayName;

    if (
      me &&
      possibleUserId &&
      me.userId.toLowerCase() === possibleUserId.toLowerCase()
    ) {
      return (
        profile?.displayName ||
        me.displayName ||
        me.email ||
        "You"
      );
    }

    return "User";
  };

  const openTaskDetail = (task: Task) => {
    setSelectedTask(task);
    setDetailOpen(true);
  };

  const closeTaskDetail = () => {
    setDetailOpen(false);
    setSelectedTask(null);
  };

  const syncTaskWithDetail = (detail: IssueDetail, commentTotal: number) => {
    setSelectedTask((current) =>
      current
        ? {
            ...current,
            title: detail.title,
            issueKey: detail.issueKey,
            tags: detail.labels?.map((label) => label.name) ?? [],
            state: detail.state,
            status: statusFromIssue(detail),
            priority: (detail.priority as Priority) ?? "MEDIUM",
            assignees: detail.assignees ?? [],
            dueDate: detail.dueDate,
            comments: commentTotal,
          }
        : current
    );

    setTasks((current) =>
      current.map((task) =>
        task.id === detail.id
          ? {
              ...task,
              title: detail.title,
              issueKey: detail.issueKey,
              tags: detail.labels?.map((label) => label.name) ?? [],
              state: detail.state,
              status: statusFromIssue(detail),
              priority: (detail.priority as Priority) ?? "MEDIUM",
              assignees: detail.assignees ?? [],
              dueDate: detail.dueDate,
              comments: commentTotal,
            }
          : task
      )
    );
  };

  const summary = useMemo(() => {
    const done = tasks.filter((task) => task.status === "Done").length;
    const urgent = tasks.filter((task) => task.priority === "URGENT").length;

    return { total: tasks.length, done, urgent };
  }, [tasks]);

  if (loading) {
    return (
      <div className={styles.page}>
        <Skeleton active paragraph={{ rows: 10 }} />
      </div>
    );
  }

  return (
    <div className={styles.page}>
      <header className={styles.summaryHeader}>
        <div className={styles.summary}>
          <span>{summary.total} total</span>
          <span>{summary.urgent} urgent</span>
          <span>{summary.done} done</span>
        </div>
      </header>

      {tasks.length === 0 ? (
        <section className={styles.emptyState}>
          <h2>No tasks assigned to you</h2>
          <p>
            Assigned issues will appear here once a project member assigns them
            to you.
          </p>
        </section>
      ) : (
        <div className={styles.tableCard}>
          <div className={styles.tableHeader}>
            <div className={styles.taskColumn}>TASK</div>
            <div>STATUS</div>
            <div>PRIORITY</div>
            <div>ASSIGNEES</div>
            <div>DUE DATE</div>
            <div>COMMENTS</div>
          </div>

          {tasks.map((task) => {
            const updating = updatingTaskIds.has(task.id);

            return (
              <div
                className={styles.tableRow}
                key={task.id}
                onClick={() => void openTaskDetail(task)}
                role="button"
                tabIndex={0}
                onKeyDown={(event) => {
                  if (event.key === "Enter") {
                    void openTaskDetail(task);
                  }
                }}
              >
                <div className={styles.taskInfo}>
                  <div className={styles.taskTitle}>
                    {task.title}
                  </div>

                  <div className={styles.tags}>
                    <span>{task.workspaceName}</span>
                    <span>{task.projectName}</span>
                    {task.tags.map((tag) => (
                      <span key={`${task.id}-${tag}`}>#{tag}</span>
                    ))}
                  </div>
                </div>

                <div onClick={(event) => event.stopPropagation()}>
                  <Select
                    className={`${styles.statusSelect} ${getStatusClass(
                      task.status
                    )}`}
                    disabled={updating || task.states.length === 0}
                    options={task.states.map((state) => ({
                      value: state.id,
                      label: state.name,
                    }))}
                    value={task.state?.id}
                    variant="borderless"
                    onChange={(stateId) =>
                      updateTask(
                        task.id,
                        () => updateIssueState(task.id, stateId),
                        "Task status updated."
                      )
                    }
                  />
                </div>

                <div onClick={(event) => event.stopPropagation()}>
                  <Select
                    className={`${styles.prioritySelect} ${getPriorityClass(
                      task.priority
                    )}`}
                    disabled={updating}
                    options={priorityOptions}
                    value={task.priority}
                    variant="borderless"
                    onChange={(priority) =>
                      updateTask(
                        task.id,
                        () => updateIssue(task.id, { priority }),
                        "Task priority updated."
                      )
                    }
                    optionRender={(option) => (
                      <span className={styles.optionWithIcon}>
                        {getPriorityIcon(option.value as Priority)}
                        {option.label}
                      </span>
                    )}
                    labelRender={({ value }) => (
                      <span className={styles.optionWithIcon}>
                        {getPriorityIcon(value as Priority)}
                        {priorityLabel(value as Priority)}
                      </span>
                    )}
                  />
                </div>

                <div className={styles.assignees}>
                  {task.assignees.length > 0 ? (
                    task.assignees.map((assignee, index) => (
                      <span
                        className={`${styles.avatar} ${getAvatarClass(index)}`}
                        key={`${task.id}-${assignee.userId}`}
                        title={displayNameForUser(assignee)}
                      >
                        {assignee.avatarUrl ? (
                          <img
                            alt={`${displayNameForUser(assignee)} avatar`}
                            src={avatarSrc(assignee.avatarUrl)}
                          />
                        ) : (
                          initials(displayNameForUser(assignee))
                        )}
                      </span>
                    ))
                  ) : (
                    <span className={styles.unassigned}>None</span>
                  )}
                </div>

                <div
                  className={`${styles.dueDate} ${
                    isOverdue(task.dueDate) ? styles.overdue : ""
                  }`}
                  onClick={(event) => event.stopPropagation()}
                >
                  <DatePicker
                    allowClear
                    className={styles.dueDatePicker}
                    disabled={updating}
                    format="DD MMM YYYY"
                    placeholder="No date"
                    value={task.dueDate ? dayjs(task.dueDate) : null}
                    variant="borderless"
                    onChange={(date) => {
                      void updateTask(
                        task.id,
                        () =>
                          updateIssue(task.id, {
                            dueDate: date ? date.format("YYYY-MM-DD") : null,
                          }),
                        "Task due date updated."
                      );
                    }}
                  />
                  <span className={styles.dueDateText}>
                    {formatDueDate(task.dueDate)}
                  </span>
                </div>

                <div className={styles.comments}>
                  <MessageOutlined />
                  <span>{task.comments}</span>
                </div>
              </div>
            );
          })}
        </div>
      )}

      <TaskDetailModal
        issueId={selectedTask?.id}
        onClose={closeTaskDetail}
        onIssueDeleted={(issueId) =>
          setTasks((current) => current.filter((task) => task.id !== issueId))
        }
        onIssueUpdated={syncTaskWithDetail}
        open={detailOpen}
        canUseAi={canUseAiFeatures(
          selectedTask?.projectRole,
          selectedTask?.workspaceRole
        )}
        onOpenBreakdown={setBreakdownIssueId}
        states={selectedTask?.states ?? []}
      />

      <TaskBreakdownModal
        issueId={breakdownIssueId}
        onExecuted={() => void loadTasks()}
        onClose={() => setBreakdownIssueId(null)}
        open={Boolean(breakdownIssueId)}
      />
    </div>
  );
}

export default MyTaskPage;
