/* eslint-disable react-refresh/only-export-components -- pure helpers are exported for unit tests */
import { useCallback, useEffect, useMemo, useRef, useState } from "react";
import type { ReactNode } from "react";
import { NavLink, Navigate, useParams, useSearchParams } from "react-router-dom";
import {
  Button,
  DatePicker,
  Form,
  Input,
  InputNumber,
  Modal,
  Segmented,
  Select,
  message,
} from "antd";
import {
  DndContext,
  DragOverlay,
  KeyboardSensor,
  PointerSensor,
  useDraggable,
  useDroppable,
  useSensor,
  useSensors,
  type DragEndEvent,
  type DragStartEvent,
} from "@dnd-kit/core";
import { API_ORIGIN } from "../config/api";
import {
  AppstoreOutlined,
  ArrowDownOutlined,
  ArrowRightOutlined,
  ArrowUpOutlined,
  CheckCircleOutlined,
  ClockCircleOutlined,
  ExclamationCircleOutlined,
  FileTextOutlined,
  MessageOutlined,
  PlusOutlined,
  TeamOutlined,
  UnorderedListOutlined,
} from "@ant-design/icons";

import {
  createIssue,
  getIssues,
  getIssueStates,
  updateIssueState,
  type Issue,
  type IssueDetail,
  type IssueState,
} from "../api/issueApi";
import {
  getProjectDetail,
  listProjectMembers,
  type Project,
} from "../api/projectApi";
import {
  getCurrentIdentity,
  getMyProfile,
  type CurrentIdentity,
  type UserProfile,
} from "../api/userApi";

import {
  listWorkspaces,
  type WorkspaceMember,
} from "../api/workspaceApi";
import {
  listIssueLabels,
  type IssueLabel,
} from "../api/issueLabelApi";
import { useAiRequest } from "../features/agent-system/useAiRequest";
import AiResult from "../features/agent-system/components/AiResult";
import type { ActionView } from "../features/agent-system/types";
import TaskDetailModal from "../components/issues/TaskDetailModal";
import TaskBreakdownModal from "../components/issues/TaskBreakdownModal";
import MemberManagementModal from "../components/members/MemberManagementModal";
import ProjectDocumentsPanel from "../components/documents/ProjectDocumentsPanel";
import styles from "./ProjectDetailPage.module.css";
import { parseUtcDate } from "../utils/dateTime";

/**
 * Project detail page with three tabs: an overview of stats/deadlines/members,
 * a drag-and-drop kanban board, and the project's documents. Also owns task
 * creation (manual or AI-suggested), the task detail modal, and member management.
 */

type ProjectTab = "overview" | "board" | "documents";
type CreateTaskMode = "manual" | "ai";

type IssueForm = {
  title: string;
  description?: string;
  stateId?: string;
  priority?: "LOW" | "MEDIUM" | "HIGH" | "URGENT";
  assigneeIds?: string[];
  labelIds?: string[];
  dueDate?: { format: (format: string) => string } | string | null;
};

type Priority = NonNullable<IssueForm["priority"]>;

const priorityColors = {
  URGENT: "#ef4444",
  HIGH: "#f59e0b",
  MEDIUM: "#6366f1",
  LOW: "#73788b",
};

const apiOrigin = API_ORIGIN;
const AI_MANAGER_WARNING = "Only managers can use this feature.";

/** Whether the given roles allow AI-assisted features (generate/summarise/breakdown). */
export function canUseAiFeatures(projectRole?: string, workspaceRole?: string) {
  return (
    projectRole === "PROJECT_ADMIN" ||
    workspaceRole === "OWNER" ||
    workspaceRole === "ADMIN"
  );
}

/** Maps a backend state category onto its display label. */
export function categoryLabel(category?: string) {
  switch (category) {
    case "STARTED":
      return "In Progress";
    case "COMPLETED":
      return "Done";
    case "CANCELLED":
      return "In Cancel";
    case "BACKLOG":
    default:
      return "To Do";
  }
}

/** Builds a 1–2 letter monogram from a name/email, or "U" as a fallback. */
function initials(value?: string) {
  return (
    value
      ?.split(/[.\s@_-]+/)
      .filter(Boolean)
      .slice(0, 2)
      .map((part) => part[0]?.toUpperCase())
      .join("") || "U"
  );
}

/** Formats a date-only value as "Mon 1" in the browser locale, or "No date". */
function formatDate(value?: string) {
  if (!value) {
    return "No date";
  }

  return new Intl.DateTimeFormat("en", {
    month: "short",
    day: "numeric",
  }).format(new Date(value));
}

/** Formats a UTC timestamp as "Mon 1", or "No date". */
export function formatTimestampDate(value?: string) {
  if (!value) {
    return "No date";
  }

  return new Intl.DateTimeFormat("en", {
    month: "short",
    day: "numeric",
  }).format(parseUtcDate(value));
}

/**
 * Fetches an avatar URL as a local blob so the browser can render it without
 * CORS or auth-cookie complications. Relative paths are resolved against the
 * API origin (with a fallback for the legacy download URL shape).
 */
async function loadAvatarBlobUrl(avatarUrl?: string) {
  if (!avatarUrl || avatarUrl === "string") {
    return "";
  }

  if (avatarUrl.startsWith("blob:") || avatarUrl.startsWith("data:")) {
    return avatarUrl;
  }

  let normalizedAvatarUrl = avatarUrl;

  const wrongDownloadPrefix = "/api/v1/files/download/";

  if (normalizedAvatarUrl.startsWith(wrongDownloadPrefix)) {
    const fileId = normalizedAvatarUrl.slice(wrongDownloadPrefix.length);
    normalizedAvatarUrl = `/api/v1/files/${fileId}/download`;
  }

  const finalUrl =
    normalizedAvatarUrl.startsWith("http://") ||
    normalizedAvatarUrl.startsWith("https://")
      ? normalizedAvatarUrl
      : `${apiOrigin}${
          normalizedAvatarUrl.startsWith("/")
            ? normalizedAvatarUrl
            : `/${normalizedAvatarUrl}`
        }`;

  const token = localStorage.getItem("accessToken");

  const headers: HeadersInit = {};

  if (token) {
    headers.Authorization = `Bearer ${token}`;
  }

  const response = await fetch(finalUrl, {
    headers,
  });

  if (!response.ok) {
    throw new Error("Failed to load avatar image.");
  }

  const blob = await response.blob();

  return URL.createObjectURL(blob);
}

function getStateTone(index: number) {
  const tones = ["todoTone", "progressTone", "doneTone", "cancelTone"];
  return tones[index % tones.length];
}

function getPriorityInfo(priority?: string): {
  label: string;
  icon: ReactNode;
  tone: string;
} {
  switch (priority) {
    case "URGENT":
      return {
        label: "Urgent",
        icon: <ExclamationCircleOutlined />,
        tone: "priorityUrgent",
      };
    case "HIGH":
      return {
        label: "High",
        icon: "↑",
        tone: "priorityHigh",
      };
    case "LOW":
      return {
        label: "Low",
        icon: "↓",
        tone: "priorityLow",
      };
    case "MEDIUM":
    default:
      return {
        label: "Medium",
        icon: "→",
        tone: "priorityMedium",
      };
  }
}

function getCreatePriorityInfo(priority?: Priority): {
  label: string;
  icon: ReactNode;
  tone: string;
} {
  switch (priority) {
    case "URGENT":
      return {
        label: "Urgent",
        icon: <ExclamationCircleOutlined />,
        tone: "priorityUrgent",
      };
    case "HIGH":
      return {
        label: "High",
        icon: <ArrowUpOutlined />,
        tone: "priorityHigh",
      };
    case "LOW":
      return {
        label: "Low",
        icon: <ArrowDownOutlined />,
        tone: "priorityLow",
      };
    case "MEDIUM":
    default:
      return {
        label: "Medium",
        icon: <ArrowRightOutlined />,
        tone: "priorityMedium",
      };
  }
}

/** Coerces an arbitrary priority string into one of the four valid values, or undefined. */
export function normalizePriority(priority?: string): Priority | undefined {
  if (
    priority === "LOW" ||
    priority === "MEDIUM" ||
    priority === "HIGH" ||
    priority === "URGENT"
  ) {
    return priority;
  }

  return undefined;
}

function ProjectDetailPage({ tab }: { tab: ProjectTab }) {
  const { projectId } = useParams();
  const [searchParams, setSearchParams] = useSearchParams();
  const [project, setProject] = useState<Project | null>(null);
  const [states, setStates] = useState<IssueState[]>([]);
  const [issues, setIssues] = useState<Issue[]>([]);
  const [members, setMembers] = useState<WorkspaceMember[]>([]);
  const [projectLabels, setProjectLabels] = useState<IssueLabel[]>([]);
  const [workspaceRole, setWorkspaceRole] = useState<string>();
  const [currentUser, setCurrentUser] = useState<CurrentIdentity | null>(null);
  const [currentProfile, setCurrentProfile] = useState<UserProfile | null>(
    null
  );
  const [currentUserAvatarUrl, setCurrentUserAvatarUrl] = useState("");

  const [loading, setLoading] = useState(true);
  const [taskModalOpen, setTaskModalOpen] = useState(false);
  const [memberModalOpen, setMemberModalOpen] = useState(false);
  const [manualIssue, setManualIssue] = useState<{ projectId?: string; id: string | null }>({ id: null });
  // Tool citations link to the existing task modal through the issue query.
  const linkedIssueId = searchParams.get("issue");
  const validLinkedIssueId = linkedIssueId && /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i.test(linkedIssueId)
    ? linkedIssueId : null;
  const selectedIssueId = validLinkedIssueId ?? (manualIssue.projectId === projectId ? manualIssue.id : null);
  const setSelectedIssueId = (id: string | null) => {
    setManualIssue({ projectId, id });
    if (searchParams.has("issue")) {
      // Closing/selecting a task removes only its deep link, retaining other filters.
      setSearchParams((current) => {
        const next = new URLSearchParams(current);
        next.delete("issue");
        return next;
      }, { replace: true });
    }
  };
  const [breakdownIssueId, setBreakdownIssueId] = useState<string | null>(null);
  const [creatingTask, setCreatingTask] = useState(false);
  const [createMode, setCreateMode] = useState<CreateTaskMode>("manual");
  const [aiRequirement, setAiRequirement] = useState("");
  const [aiExpectedCount, setAiExpectedCount] = useState<number | null>(3);
  const aiRun = useAiRequest(`${projectId ?? ""}:${taskModalOpen}`);
  const aiGenerating = aiRun.pending;
  const [aiActionStatuses, setAiActionStatuses] = useState<Record<string, ActionView["status"]>>({});
  const [closeWarningOpen, setCloseWarningOpen] = useState(false);
  const [pendingActionCount, setPendingActionCount] = useState(0);
  const [error, setError] = useState("");
  const [taskForm] = Form.useForm<IssueForm>();
  const watchedPriority = Form.useWatch("priority", taskForm) ?? "MEDIUM";

  // Reuse the current project loader in effects and manual refresh callbacks.
  const loadProject = useCallback(async () => {
    if (!projectId) {
      return;
    }

    try {
      setLoading(true);

      const [
        projectDetail,
        stateList,
        issuePage,
        memberPage,
        labelList,
        workspacePage,
      ] =
        await Promise.all([
          getProjectDetail(projectId),
          getIssueStates(projectId),
          getIssues(projectId),
          listProjectMembers(projectId),
          listIssueLabels(projectId),
          listWorkspaces({ page: 1, size: 100 }),
        ]);

      const currentWorkspace = workspacePage.items.find(
        (workspace) => workspace.id === projectDetail.workspaceId
      );

      setProject(projectDetail);
      setStates(stateList);
      setIssues(issuePage.items ?? []);
      setMembers(memberPage.items ?? []);
      setProjectLabels(labelList);
      setWorkspaceRole(
        currentWorkspace?.currentUserRole ?? currentWorkspace?.role
      );
      setError("");

      try {
        const identity = await getCurrentIdentity();
        setCurrentUser(identity);

        try {
          const myProfile = await getMyProfile();
          setCurrentProfile(myProfile);

          if (myProfile.avatarUrl) {
            try {
              const avatarBlobUrl = await loadAvatarBlobUrl(
                myProfile.avatarUrl
              );
              setCurrentUserAvatarUrl(avatarBlobUrl);
            } catch (avatarError) {
              console.error("Failed to load current user avatar:", avatarError);
              setCurrentUserAvatarUrl("");
            }
          } else {
            setCurrentUserAvatarUrl("");
          }
        } catch (profileError) {
          console.error("Failed to load current user profile:", profileError);
          setCurrentProfile(null);
          setCurrentUserAvatarUrl("");
        }
      } catch (identityError) {
        console.error("Failed to load current user:", identityError);
      }
    } catch (err) {
      console.error(err);
      setError("Failed to load project.");
    } finally {
      setLoading(false);
    }
  }, [projectId]);

  useEffect(() => {
    void loadProject();
  }, [loadProject]);

  const refreshProjectMembers = async () => {
    if (!projectId) return;
    const memberPage = await listProjectMembers(projectId);
    setMembers(memberPage.items ?? []);
  };

  const stats = useMemo(() => {
    const completed = issues.filter(
      (issue) => issue.state?.category === "COMPLETED"
    ).length;

    const inProgress = issues.filter(
      (issue) => issue.state?.category === "STARTED"
    ).length;

    const overdue = issues.filter((issue) => {
      if (!issue.dueDate || issue.state?.category === "COMPLETED") {
        return false;
      }

      const today = new Date();
      today.setHours(0, 0, 0, 0);
      return new Date(issue.dueDate) < today;
    }).length;

    const progress = issues.length
      ? Math.round((completed / issues.length) * 100)
      : 0;

    return { completed, inProgress, overdue, progress };
  }, [issues]);

  const priorityCounts = useMemo(() => {
    return issues.reduce<Record<string, number>>((acc, issue) => {
      const priority = issue.priority ?? "MEDIUM";
      acc[priority] = (acc[priority] ?? 0) + 1;
      return acc;
    }, {});
  }, [issues]);

  const upcomingIssues = useMemo(() => {
    return [...issues]
      .filter((issue) => issue.dueDate)
      .sort((a, b) => (a.dueDate ?? "").localeCompare(b.dueDate ?? ""))
      .slice(0, 4);
  }, [issues]);

  const assigneeOptions = useMemo(() => {
    const membersByUserId = new Map<string, WorkspaceMember>();

    members.forEach((member) => {
      membersByUserId.set(member.userId, member);
    });

    if (currentUser?.userId && !membersByUserId.has(currentUser.userId)) {
      membersByUserId.set(currentUser.userId, {
        id: currentUser.userId,
        userId: currentUser.userId,
        email: currentUser.email,
        displayName: currentProfile?.displayName || currentUser.displayName,
        role: "MEMBER",
      });
    }

    return Array.from(membersByUserId.values()).map((member) => ({
      value: member.userId,
      label: member.displayName || member.email || member.userId,
      avatarUrl: member.avatarUrl,
    }));
  }, [currentProfile, currentUser, members]);

  const openCurrentUserProfile = () => {
    window.dispatchEvent(new Event("open-profile-modal"));
  };

  const canUseAi = useMemo(
    () => canUseAiFeatures(project?.currentUserRole, workspaceRole),
    [project?.currentUserRole, workspaceRole]
  );

  const showAiManagerWarning = () => {
    message.warning(AI_MANAGER_WARNING);
  };

  const openTaskModal = () => {
    setAiActionStatuses({});
    setCloseWarningOpen(false);
    taskForm.resetFields();
    setCreateMode("manual");
    setAiRequirement("");
    setAiExpectedCount(3);
    aiRun.reset();
    setTaskModalOpen(true);
  };

  const dismissTaskModal = () => {
    if (aiGenerating) return;
    setCloseWarningOpen(false);
    setAiActionStatuses({});
    setTaskModalOpen(false);
    taskForm.resetFields();
    setCreateMode("manual");
    setAiRequirement("");
    setAiExpectedCount(3);
    aiRun.reset();
  };

  const closeTaskModal = () => {
    if (aiGenerating) return;
    // Evaluate expiry at the user's close attempt, not during React rendering.
    const now = Date.now();
    const remaining = aiRun.view.actions.filter((proposal) => {
      const status = aiActionStatuses[proposal.actionId] ?? "PROPOSED";
      return (status === "PROPOSED" || status === "EXECUTING") && Date.parse(proposal.expiresAt) > now;
    }).length;
    setPendingActionCount(remaining);
    // Closing the view does not reject or execute pending backend actions.
    if (remaining > 0) setCloseWarningOpen(true);
    else dismissTaskModal();
  };

  const handleCreateTask = async (values: IssueForm) => {
    if (!projectId) {
      return;
    }

    try {
      setCreatingTask(true);

      const dueDate =
        values.dueDate && typeof values.dueDate !== "string"
          ? values.dueDate.format("YYYY-MM-DD")
          : values.dueDate || undefined;

      const issue = await createIssue(projectId, {
        title: values.title,
        description: values.description,
        stateId: values.stateId,
        priority: values.priority,
        assigneeIds: values.assigneeIds ?? [],
        labelIds: values.labelIds ?? [],
        dueDate,
      });

      setIssues((current) => [issue, ...current]);
      closeTaskModal();
      message.success("Task created.");
      window.dispatchEvent(new Event("project-created"));
    } catch (err) {
      console.error(err);
      message.error("Failed to create task.");
    } finally {
      setCreatingTask(false);
    }
  };

  const refreshAiTasks = () => {
    if (!projectId) return;
    // Reuse the sidebar refresh signal after a confirmed AI action, independently of this list read.
    window.dispatchEvent(new Event("project-created"));
    void getIssues(projectId).then((page) => setIssues(page.items)).catch(() => message.error("The action was executed, but the task list could not be updated. Please refresh the page."));
  };

  const handleGenerateSuggestions = async () => {
    if (!projectId || aiGenerating) return;
    if (!canUseAi) { showAiManagerWarning(); return; }
    const requirement = aiRequirement.trim();
    if (!requirement) { message.warning("Please describe what you want AI to generate."); return; }
    setAiActionStatuses({});
    await aiRun.start({ projectId, agentId: "planning",
      message: `Generate at most ${aiExpectedCount ?? 3} tasks from the following requirements and propose creation actions for confirmation.\n${requirement}` });
  };

  const handleMoveIssue = async (issueId: string, stateId: string) => {
    const previousIssue = issues.find((issue) => issue.id === issueId);
    const targetState = states.find((state) => state.id === stateId);

    if (
      !previousIssue ||
      !targetState ||
      previousIssue.state?.id === targetState.id
    ) {
      return;
    }

    setIssues((current) =>
      current.map((issue) =>
        issue.id === issueId
          ? {
              ...issue,
              state: {
                id: targetState.id,
                name: targetState.name,
                category: targetState.category,
              },
            }
          : issue
      )
    );

    try {
      const updatedIssue = await updateIssueState(issueId, stateId);

      setIssues((current) =>
        current.map((issue) =>
          issue.id === issueId ? { ...issue, ...updatedIssue } : issue
        )
      );

      window.dispatchEvent(new Event("project-created"));
    } catch (err) {
      console.error(err);
      setIssues((current) =>
        current.map((issue) =>
          issue.id === issueId ? previousIssue : issue
        )
      );
      message.error("Failed to move task.");
    }
  };

  if (!projectId) {
    return <Navigate to="/workspace" replace />;
  }

  if (loading) {
    return <div className={styles.page}>Loading project...</div>;
  }

  if (error || !project) {
    return <div className={styles.page}>{error || "Project not found."}</div>;
  }

  return (
    <div className={styles.page}>
      <nav className={styles.tabs}>
        <NavLink
          className={tab === "overview" ? styles.activeTab : ""}
          to={`/projects/${projectId}/overview`}
        >
          <AppstoreOutlined /> Overview
        </NavLink>

        <NavLink
          className={tab === "board" ? styles.activeTab : ""}
          to={`/projects/${projectId}/board`}
        >
          <UnorderedListOutlined /> Board
        </NavLink>

        <NavLink
          className={tab === "documents" ? styles.activeTab : ""}
          to={`/projects/${projectId}/documents`}
        >
          <FileTextOutlined /> Documents
        </NavLink>

        <button className={styles.primaryButton} onClick={openTaskModal}>
          <PlusOutlined /> New Task
        </button>
      </nav>

      {tab === "overview" ? (
        <div className={styles.overviewGrid}>
          <main className={styles.overviewMain}>
            <section className={styles.progressCard}>
              <div className={styles.cardTitle}>
                <strong>Overall Progress</strong>
                <span>{stats.progress}%</span>
              </div>

              <div className={styles.progressTrack}>
                <i style={{ width: `${stats.progress}%` }} />
              </div>

              <div className={styles.stateSummary}>
                {states.map((state) => (
                  <div key={state.id}>
                    <strong>
                      {
                        issues.filter((issue) => issue.state?.id === state.id)
                          .length
                      }
                    </strong>
                    <span>{state.name || categoryLabel(state.category)}</span>
                  </div>
                ))}
              </div>
            </section>

            <section className={styles.statGrid}>
              <StatCard
                icon={<AppstoreOutlined />}
                label="Total Tasks"
                value={issues.length}
                tone="purple"
              />

              <StatCard
                icon={<CheckCircleOutlined />}
                label="Completed"
                value={stats.completed}
                tone="green"
              />

              <StatCard
                icon={<ClockCircleOutlined />}
                label="In Progress"
                value={stats.inProgress}
                tone="orange"
              />

              <StatCard
                icon={<ExclamationCircleOutlined />}
                label="Overdue"
                value={stats.overdue}
                tone="red"
              />
            </section>

            <section className={styles.deadlineCard}>
              <h2>Upcoming Deadlines</h2>

              {upcomingIssues.length === 0 ? (
                <p className={styles.empty}>No upcoming deadlines.</p>
              ) : (
                upcomingIssues.map((issue) => (
                  <div className={styles.deadlineItem} key={issue.id}>
                    <span />
                    <strong>{issue.title}</strong>
                    <time>{formatDate(issue.dueDate)}</time>
                  </div>
                ))
              )}
            </section>
          </main>

          <aside className={styles.overviewAside}>
            <section className={styles.sideCard}>
              <h2>Project Info</h2>
              <InfoRow label="Status" value={project.status || "Active"} />
              <InfoRow label="Created" value={formatTimestampDate(project.createdAt)} />
              <InfoRow label="Network" value="Internal" />
            </section>

            <section className={styles.sideCard}>
              <div className={styles.sideCardHeading}>
                <h2>Members</h2>
                <button
                  aria-label="Manage project members"
                  className={styles.manageMembersButton}
                  type="button"
                  onClick={() => setMemberModalOpen(true)}
                >
                  <TeamOutlined /> Manage
                </button>
              </div>

              {members.slice(0, 5).map((member) => {
                const isCurrentUser =
                  Boolean(currentUser?.userId) &&
                  member.userId === currentUser?.userId;

                const displayName = isCurrentUser
                  ? currentProfile?.displayName ||
                    currentUser?.displayName ||
                    member.displayName ||
                    member.email ||
                    "User"
                  : member.displayName || member.email || "User";

                const email = isCurrentUser
                  ? currentUser?.email || member.email || ""
                  : member.email || "";

                const avatarUrl = isCurrentUser ? currentUserAvatarUrl : "";

                const memberContent = (
                  <>
                    <span className={styles.memberAvatar}>
                      {avatarUrl ? (
                        <img src={avatarUrl} alt={`${displayName} avatar`} />
                      ) : (
                        initials(displayName || email)
                      )}
                    </span>

                    <div className={styles.memberInfo}>
                      <strong>{displayName}</strong>
                      <small>{member.role}</small>
                    </div>

                    {isCurrentUser ? (
                      <div className={styles.memberProfileCard}>
                        <div className={styles.memberProfileHeader}>
                          <span className={styles.memberProfileAvatar}>
                            {avatarUrl ? (
                              <img
                                src={avatarUrl}
                                alt={`${displayName} avatar`}
                              />
                            ) : (
                              initials(displayName || email)
                            )}
                          </span>

                          <div>
                            <strong>{displayName}</strong>
                            <small>{email}</small>
                          </div>
                        </div>

                        <p>View and edit your profile</p>
                      </div>
                    ) : null}
                  </>
                );

                return isCurrentUser ? (
                  <button
                    type="button"
                    className={`${styles.memberRow} ${styles.memberRowClickable}`}
                    key={member.id}
                    onClick={openCurrentUserProfile}
                  >
                    {memberContent}
                  </button>
                ) : (
                  <div className={styles.memberRow} key={member.id}>
                    {memberContent}
                  </div>
                );
              })}
            </section>

            <section className={styles.sideCard}>
              <h2>Priority Breakdown</h2>

              {(["URGENT", "HIGH", "MEDIUM", "LOW"] as const).map(
                (priority) => {
                  const count = priorityCounts[priority] ?? 0;
                  const width = issues.length
                    ? Math.round((count / issues.length) * 100)
                    : 0;

                  return (
                    <div className={styles.priorityRow} key={priority}>
                      <span>{priority}</span>
                      <b>{count}</b>

                      <div>
                        <i
                          style={{
                            width: `${width}%`,
                            backgroundColor: priorityColors[priority],
                          }}
                        />
                      </div>
                    </div>
                  );
                }
              )}
            </section>
          </aside>
        </div>
      ) : tab === "documents" ? (
        <ProjectDocumentsPanel projectId={project.id} workspaceId={project.workspaceId} />
      ) : (
        <ProjectBoard
          issues={issues}
          states={states}
          onMoveIssue={handleMoveIssue}
          onOpenIssue={setSelectedIssueId}
        />
      )}

      <TaskDetailModal
        issueId={selectedIssueId}
        onClose={() => setSelectedIssueId(null)}
        onIssueDeleted={(issueId) =>
          setIssues((current) =>
            current.filter((issue) => issue.id !== issueId)
          )
        }
        onIssueUpdated={(updatedIssue: IssueDetail, commentTotal: number) =>
          setIssues((current) =>
            current.map((issue) =>
              issue.id === updatedIssue.id
                ? {
                    ...issue,
                    ...updatedIssue,
                    commentCount: commentTotal,
                  }
                : issue
            )
          )
        }
        open={Boolean(selectedIssueId)}
        canUseAi={canUseAi}
        onOpenBreakdown={setBreakdownIssueId}
        states={states}
      />

      <MemberManagementModal
        currentUserRole={project.currentUserRole}
        onChanged={refreshProjectMembers}
        onClose={() => setMemberModalOpen(false)}
        open={memberModalOpen}
        projectId={project.id}
        scope="project"
        workspaceId={project.workspaceId}
      />

      <TaskBreakdownModal
        issueId={breakdownIssueId}
        onClose={() => setBreakdownIssueId(null)}
        projectId={project.id}
        onExecuted={refreshAiTasks}
        open={Boolean(breakdownIssueId)}
      />

      <Modal
        centered
        className={styles.createTaskModal}
        title="Create New Task"
        open={taskModalOpen}
        zIndex={1200}
        okText="Create Task"
        cancelText="Cancel"
        confirmLoading={creatingTask}
        width={720}
        onCancel={closeTaskModal}
        closable={!aiGenerating}
        mask={{ closable: !aiGenerating }}
        keyboard={!aiGenerating}
        onOk={() => taskForm.submit()}
        footer={createMode === "manual" ? undefined : null}
      >
        <Segmented
          block
          className={styles.createModeSwitch}
          value={createMode}
          disabled={aiGenerating}
          onChange={(value) => {
            if (value === "ai" && !canUseAi) {
              showAiManagerWarning();
              return;
            }

            setCreateMode(value as CreateTaskMode);
          }}
          options={[
            { label: "Manual", value: "manual" },
            { label: "AI Suggest", value: "ai" },
          ]}
        />

        {createMode === "manual" ? (
          <Form
            className={styles.createTaskForm}
            form={taskForm}
            layout="vertical"
            requiredMark={false}
            onFinish={handleCreateTask}
          >
            <Form.Item
              label="Task title"
              name="title"
              rules={[{ required: true, message: "Please enter a task title" }]}
            >
              <Input placeholder="What needs to be done?" />
            </Form.Item>

            <Form.Item label="Description" name="description">
              <Input.TextArea
                rows={4}
                placeholder="Describe the task..."
              />
            </Form.Item>

            <div className={styles.taskFormGrid}>
              <Form.Item label="Status" name="stateId">
                <Select
                  className={styles.createTaskStatusSelect}
                  placeholder="Select status"
                  options={states.map((state) => ({
                    value: state.id,
                    label: state.name,
                  }))}
                  optionFilterProp="label"
                />
              </Form.Item>

              <Form.Item label="Priority" name="priority">
                <Select
                  className={`${styles.createTaskPrioritySelect} ${
                    styles[getCreatePriorityInfo(watchedPriority).tone]
                  }`}
                  placeholder="Select priority"
                  options={[
                    { value: "LOW", label: "Low" },
                    { value: "MEDIUM", label: "Medium" },
                    { value: "HIGH", label: "High" },
                    { value: "URGENT", label: "Urgent" },
                  ]}
                  optionRender={(option) => {
                    const priority = option.value as Priority;
                    const info = getCreatePriorityInfo(priority);

                    return (
                      <span
                        className={`${styles.createTaskOptionWithIcon} ${
                          styles[info.tone]
                        }`}
                      >
                        {info.icon}
                        {option.label}
                      </span>
                    );
                  }}
                  labelRender={({ value }) => {
                    const priority = value as Priority;
                    const info = getCreatePriorityInfo(priority);

                    return (
                      <span className={styles.createTaskOptionWithIcon}>
                        {info.icon}
                        {info.label}
                      </span>
                    );
                  }}
                />
              </Form.Item>
            </div>

            <Form.Item label="Assignees" name="assigneeIds">
              <Select
                mode="multiple"
                placeholder="No assignees yet"
                options={assigneeOptions}
                optionFilterProp="label"
              />
            </Form.Item>

            <div className={styles.taskFormGrid}>
              <Form.Item label="Due Date" name="dueDate">
                <div className={styles.createTaskDateShell}>
                  <DatePicker
                    className={styles.createTaskDatePicker}
                    format="DD MMM YYYY"
                    placeholder=""
                    variant="borderless"
                  />
                </div>
              </Form.Item>

              <Form.Item label="Tags" name="labelIds">
                <Select
                  mode="multiple"
                  placeholder={
                    projectLabels.length
                      ? "UI, Feature, Bug"
                      : "No labels configured for this project"
                  }
                  options={projectLabels.map((label) => ({
                    value: label.id,
                    label: label.name,
                  }))}
                  optionFilterProp="label"
                />
              </Form.Item>
            </div>
          </Form>
        ) : (
          <div className={styles.aiSuggestPanel}>
            <div className={styles.aiSuggestIntro}>
              <strong>Generate task suggestions</strong>
              <span>
                Task proposals for this project's upcoming work, including scope,
                priorities, ownership, and target dates.
              </span>
            </div>

            <label className={styles.aiField}>
              <span>Requirement</span>
              <Input.TextArea
                rows={4}
                value={aiRequirement}
                maxLength={3500}
                disabled={aiGenerating}
                onChange={(event) => setAiRequirement(event.target.value)}
                placeholder="Describe the feature, bug, or work you want to break into a task..."
              />
            </label>

            <div className={styles.aiGenerateRow}>
              <label>
                <span>Suggestions</span>
                <InputNumber
                  min={1}
                  max={20}
                  value={aiExpectedCount}
                  disabled={aiGenerating}
                  onChange={setAiExpectedCount}
                />
              </label>

              <Button
                type="primary"
                loading={aiGenerating}
                onClick={handleGenerateSuggestions}
              >
                Generate
              </Button>
            </div>

            <div className={styles.aiSuggestionList}>
              {aiRun.view.status === "IDLE" ? <p className={styles.aiEmpty}>No task proposals yet.</p>
                : <AiResult view={aiRun.view} pending={aiRun.pending} projectId={projectId} loadedTasks={issues} actionPresentation="list"
                    onRetry={aiRun.canRetry ? () => void aiRun.retry() : undefined} onExecuted={refreshAiTasks}
                    onActionProcessed={(action) => setAiActionStatuses((current) => ({ ...current, [action.actionId]: action.status }))} />}
            </div>
          </div>
        )}
      </Modal>
      {/* Keep reviewing is primary; dismissing the warning never closes the task dialog. */}
      <Modal title="Unreviewed task suggestions" open={closeWarningOpen} centered zIndex={1400}
        onCancel={() => setCloseWarningOpen(false)}
        footer={[
          <Button key="review" type="primary" onClick={() => setCloseWarningOpen(false)}>Keep reviewing</Button>,
          <Button key="close" type="primary" danger disabled={aiGenerating} onClick={dismissTaskModal}>Close anyway</Button>,
        ]}>
        <p>{pendingActionCount} task suggestion{pendingActionCount === 1 ? "" : "s"} still {pendingActionCount === 1 ? "needs" : "need"} an Execute or Reject decision.</p>
        <p>Closing does not execute or reject these actions.</p>
      </Modal>
    </div>
  );
}

function StatCard({
  icon,
  label,
  value,
  tone,
}: {
  icon: ReactNode;
  label: string;
  value: number;
  tone: string;
}) {
  return (
    <section className={styles.statCard}>
      <span className={`${styles.statIcon} ${styles[tone]}`}>{icon}</span>

      <div>
        <strong>{value}</strong>
        <p>{label}</p>
      </div>
    </section>
  );
}

function InfoRow({ label, value }: { label: string; value: string }) {
  return (
    <div className={styles.infoRow}>
      <span>{label}</span>
      <strong>{value}</strong>
    </div>
  );
}

function ProjectBoard({
  issues,
  states,
  onMoveIssue,
  onOpenIssue,
}: {
  issues: Issue[];
  states: IssueState[];
  onMoveIssue: (issueId: string, stateId: string) => Promise<void>;
  onOpenIssue: (issueId: string) => void;
}) {
  const [activeIssueId, setActiveIssueId] = useState<string | null>(null);
  const [movingIssueIds, setMovingIssueIds] = useState<Set<string>>(
    () => new Set()
  );
  const sensors = useSensors(
    useSensor(PointerSensor, {
      activationConstraint: { distance: 6 },
    }),
    useSensor(KeyboardSensor)
  );
  const activeIssue = issues.find((issue) => issue.id === activeIssueId);
  const suppressClickIssueId = useRef<string | null>(null);

  const handleDragStart = (event: DragStartEvent) => {
    setActiveIssueId(String(event.active.id));
  };

  const handleDragEnd = async (event: DragEndEvent) => {
    const issueId = String(event.active.id);
    const targetStateId = event.over ? String(event.over.id) : null;

    setActiveIssueId(null);
    suppressClickIssueId.current = issueId;

    window.setTimeout(() => {
      if (suppressClickIssueId.current === issueId) {
        suppressClickIssueId.current = null;
      }
    }, 150);

    if (!targetStateId) {
      return;
    }

    const issue = issues.find((item) => item.id === issueId);
    if (!issue || issue.state?.id === targetStateId) {
      return;
    }

    setMovingIssueIds((current) => {
      const next = new Set(current);
      next.add(issueId);
      return next;
    });

    try {
      await onMoveIssue(issueId, targetStateId);
    } finally {
      setMovingIssueIds((current) => {
        const next = new Set(current);
        next.delete(issueId);
        return next;
      });
    }
  };

  return (
    <section className={styles.boardSection}>
      <DndContext
        sensors={sensors}
        onDragCancel={() => setActiveIssueId(null)}
        onDragEnd={(event) => void handleDragEnd(event)}
        onDragStart={handleDragStart}
      >
        <div className={styles.boardColumns}>
          {states.map((state, index) => (
            <BoardColumn
              disabledIssueIds={movingIssueIds}
              index={index}
              issues={issues.filter((issue) => issue.state?.id === state.id)}
              key={state.id}
              onOpenIssue={(issueId) => {
                if (suppressClickIssueId.current !== issueId) {
                  onOpenIssue(issueId);
                }
              }}
              state={state}
            />
          ))}
        </div>

        <DragOverlay>
          {activeIssue ? (
            <article
              className={`${styles.issueCard} ${styles.dragOverlayCard}`}
            >
              <IssueCardContent issue={activeIssue} />
            </article>
          ) : null}
        </DragOverlay>
      </DndContext>
    </section>
  );
}

function avatarSrc(value?: string) {
  if (!value) return undefined;
  if (value.startsWith("http")) return value;
  return new URL(value, apiOrigin).toString();
}

/**
 * Derives a soft tinted background for a label color. Supports 3- and 6-digit
 * hex; anything else falls back to a default lavender tone.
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

function BoardColumn({
  disabledIssueIds,
  index,
  issues,
  onOpenIssue,
  state,
}: {
  disabledIssueIds: Set<string>;
  index: number;
  issues: Issue[];
  onOpenIssue: (issueId: string) => void;
  state: IssueState;
}) {
  const { isOver, setNodeRef } = useDroppable({ id: state.id });

  return (
    <div
      className={`${styles.boardColumn} ${
        isOver ? styles.boardColumnOver : ""
      }`}
      ref={setNodeRef}
    >
      <h3>
        <span
          className={`${styles.stateDot} ${styles[getStateTone(index)]}`}
        />
        {state.name}
        <b>{issues.length}</b>
      </h3>

      <div className={styles.columnDropZone}>
        {issues.map((issue) => (
          <DraggableIssueCard
            disabled={disabledIssueIds.has(issue.id)}
            issue={issue}
            key={issue.id}
            onOpen={() => onOpenIssue(issue.id)}
          />
        ))}
      </div>
    </div>
  );
}

function DraggableIssueCard({
  disabled,
  issue,
  onOpen,
}: {
  disabled: boolean;
  issue: Issue;
  onOpen: () => void;
}) {
  const { attributes, isDragging, listeners, setNodeRef } = useDraggable({
    disabled,
    id: issue.id,
  });

  return (
    <article
      className={`${styles.issueCard} ${
        isDragging ? styles.issueCardDragging : ""
      } ${disabled ? styles.issueCardUpdating : ""}`}
      onClick={onOpen}
      ref={setNodeRef}
      {...listeners}
      {...attributes}
    >
      <IssueCardContent issue={issue} />
    </article>
  );
}

function IssueCardContent({ issue }: { issue: Issue }) {
  const priority = getPriorityInfo(issue.priority);
  const visibleLabels = issue.labels?.slice(0, 3) ?? [];

  return (
    <>
      {visibleLabels.length > 0 ? (
        <div className={styles.tagRow}>
          {visibleLabels.map((label) => (
            <span
              key={label.id}
              style={{
                backgroundColor: labelBackground(label.color),
                color: label.color || "#7c3aed",
              }}
            >
              {label.name}
            </span>
          ))}
        </div>
      ) : null}

      <h4 className={visibleLabels.length ? "" : styles.titleWithoutLabels}>
        {issue.title}
      </h4>

      <p className={`${styles.priorityLabel} ${styles[priority.tone]}`}>
        <span className={styles.priorityIcon}>{priority.icon}</span>
        {priority.label}
      </p>

      <footer className={styles.cardFooter}>
        <div className={styles.cardAssignees}>
          {issue.assignees?.length ? (
            <>
              {issue.assignees.slice(0, 3).map((assignee) => (
                <span
                  className={styles.cardAssigneeAvatar}
                  key={assignee.userId}
                  title={assignee.displayName || "User"}
                >
                  {assignee.avatarUrl ? (
                    <img
                      alt={`${assignee.displayName || "User"} avatar`}
                      src={avatarSrc(assignee.avatarUrl)}
                    />
                  ) : (
                    initials(assignee.displayName)
                  )}
                </span>
              ))}
              {issue.assignees.length > 3 ? (
                <span className={styles.extraAssignees}>
                  +{issue.assignees.length - 3}
                </span>
              ) : null}
            </>
          ) : (
            <span className={styles.cardUnassigned}>Unassigned</span>
          )}
        </div>

        <div className={styles.cardMeta}>
          <span className={styles.commentMeta}>
            <MessageOutlined />
            {issue.commentCount ?? 0}
          </span>
          <time>{formatDate(issue.dueDate)}</time>
        </div>
      </footer>
    </>
  );
}

export default ProjectDetailPage;
