/* eslint-disable react-refresh/only-export-components -- pure helpers are exported for unit tests */
import { useCallback, useEffect, useMemo, useState } from "react";
import type { ReactNode } from "react";
import { useNavigate, useParams } from "react-router-dom";
import { Button, Dropdown, Form, Input, Modal, Skeleton, message } from "antd";
import {
  ArrowRightOutlined,
  CalendarOutlined,
  CheckSquareOutlined,
  DeleteOutlined,
  PlusCircleFilled,
  ProjectOutlined,
  SettingOutlined,
  TagsOutlined,
  TeamOutlined,
  ThunderboltFilled,
} from "@ant-design/icons";

import { listProjectIssues, type Issue } from "../api/issueApi";
import {
  createProject,
  deleteProject,
  listProjectMembers,
  listWorkspaceProjects,
  type Project,
} from "../api/projectApi";
import {
  createWorkspace,
  deleteWorkspace,
  listWorkspaceMembers,
  listWorkspaces,
  updateWorkspace,
  type Workspace,
  type WorkspaceMember,
} from "../api/workspaceApi";
import ProjectLabelManagerModal from "../components/issues/ProjectLabelManagerModal";
import MemberManagementModal from "../components/members/MemberManagementModal";
import styles from "./WorkspacePage.module.css";
import { parseUtcDate } from "../utils/dateTime";

/**
 * Workspace page: workspace info, stats, project cards, and the create/settings
 * modals. Also hosts label and member management for the active workspace.
 */

type ProjectView = {
  project: Project;
  issues: Issue[];
  members: WorkspaceMember[];
};

type ProjectForm = {
  name: string;
  identifier: string;
  description?: string;
};

type WorkspaceForm = {
  name: string;
  description?: string;
};

const accentColors = ["#6366f1", "#35c983", "#8b5cf6", "#f59e0b"];

/**
 * Derives a project identifier from its name: the first letters of each word,
 * uppercased, capped at 6 chars, followed by a random 2-digit suffix. Falls
 * back to `PRJ` + suffix for empty/symbol-only names.
 */
export function projectIdentifierFromName(name?: string) {
  const prefix =
    name
      ?.trim()
      .split(/\s+/)
      .map((word) => word[0])
      .join("")
      .replace(/[^a-zA-Z0-9]/g, "")
      .toUpperCase()
      .slice(0, 6) || "PRJ";

  return `${prefix}${Math.floor(10 + Math.random() * 90)}`;
}

function WorkspacePage() {
  const navigate = useNavigate();
  const { workspaceId } = useParams();
  const [workspace, setWorkspace] = useState<Workspace | null>(null);
  const [projects, setProjects] = useState<ProjectView[]>([]);
  const [workspaceMembers, setWorkspaceMembers] = useState<WorkspaceMember[]>(
    []
  );
  const [loading, setLoading] = useState(true);
  const [creating, setCreating] = useState(false);
  const [modalOpen, setModalOpen] = useState(false);
  const [creatingWorkspace, setCreatingWorkspace] = useState(false);
  const [workspaceModalOpen, setWorkspaceModalOpen] = useState(false);
  const [settingsOpen, setSettingsOpen] = useState(false);
  const [savingWorkspace, setSavingWorkspace] = useState(false);
  const [memberModalOpen, setMemberModalOpen] = useState(false);
  const [labelProject, setLabelProject] = useState<Project | null>(null);
  const [form] = Form.useForm<ProjectForm>();
  const [workspaceForm] = Form.useForm<WorkspaceForm>();
  const [settingsForm] = Form.useForm<WorkspaceForm>();

  // Keep event subscriptions stable until their workspace/navigation scope changes.
  const loadWorkspace = useCallback(async () => {
    try {
      setLoading(true);
      const workspacePage = await listWorkspaces();
      const currentWorkspace =
        workspacePage.items.find((item) => item.id === workspaceId) ??
        workspacePage.items[0] ??
        null;

      if (!workspaceId && currentWorkspace) {
        navigate(`/workspace/${currentWorkspace.id}`, { replace: true });
      }

      setWorkspace(currentWorkspace);

      if (!currentWorkspace) {
        setProjects([]);
        setWorkspaceMembers([]);
        return;
      }

      const [projectPage, memberPage] = await Promise.all([
        listWorkspaceProjects(currentWorkspace.id),
        listWorkspaceMembers(currentWorkspace.id),
      ]);

      setWorkspaceMembers(memberPage.items);

      const projectViews = await Promise.all(
        projectPage.items.map(async (project) => {
          const [issuePage, projectMemberPage] = await Promise.all([
            listProjectIssues(project.id),
            listProjectMembers(project.id),
          ]);

          return {
            project,
            issues: issuePage.items,
            members: projectMemberPage.items,
          };
        })
      );

      setProjects(projectViews);
    } catch (error) {
      console.error(error);
      message.error("Failed to load workspace data.");
    } finally {
      setLoading(false);
    }
  }, [navigate, workspaceId]);

  useEffect(() => {
    const handleProjectCreated = () => {
      void loadWorkspace();
    };

    void loadWorkspace();
    window.addEventListener("project-created", handleProjectCreated);

    return () => {
      window.removeEventListener("project-created", handleProjectCreated);
    };
  }, [loadWorkspace]);

  const refreshWorkspaceMembers = async () => {
    if (!workspace) return;
    const memberPage = await listWorkspaceMembers(workspace.id);
    setWorkspaceMembers(memberPage.items);
  };

  const stats = useMemo(() => {
    const issues = projects.flatMap((item) => item.issues);
    const completed = issues.filter(
      (issue) => issue.state?.category === "COMPLETED"
    ).length;

    return {
      totalProjects: projects.length,
      totalTasks: issues.length,
      completed,
      teamMembers: workspaceMembers.length,
    };
  }, [projects, workspaceMembers]);

  const handleCreateProject = async (values: ProjectForm) => {
    if (!workspace) {
      message.warning("Create a workspace before adding projects.");
      return;
    }

    try {
      setCreating(true);
      await createProject(workspace.id, {
        name: values.name,
        identifier: values.identifier.toUpperCase(),
        description: values.description,
      });
      message.success("Project created.");
      setModalOpen(false);
      form.resetFields();
      window.dispatchEvent(new Event("project-created"));
      await loadWorkspace();
    } catch (error) {
      console.error(error);
      message.error(
        error instanceof Error ? error.message : "Failed to create project."
      );
    } finally {
      setCreating(false);
    }
  };

  const handleCreateWorkspace = async (values: WorkspaceForm) => {
    try {
      setCreatingWorkspace(true);
      const createdWorkspace = await createWorkspace(values);
      message.success("Workspace created.");
      setWorkspaceModalOpen(false);
      workspaceForm.resetFields();
      window.dispatchEvent(new Event("workspace-created"));
      navigate(`/workspace/${createdWorkspace.id}`);
    } catch (error) {
      console.error(error);
      message.error(
        error instanceof Error ? error.message : "Failed to create workspace."
      );
    } finally {
      setCreatingWorkspace(false);
    }
  };

  const openWorkspaceSettings = () => {
    if (!workspace) {
      return;
    }

    settingsForm.setFieldsValue({
      name: workspace.name,
      description: workspace.description,
    });
    setSettingsOpen(true);
  };

  const handleUpdateWorkspace = async (values: WorkspaceForm) => {
    if (!workspace) {
      return;
    }

    try {
      setSavingWorkspace(true);
      const updatedWorkspace = await updateWorkspace(workspace.id, {
        name: values.name,
        description: values.description,
      });
      setWorkspace((current) =>
        current ? { ...current, ...updatedWorkspace } : updatedWorkspace
      );
      setSettingsOpen(false);
      settingsForm.resetFields();
      message.success("Workspace updated.");
      window.dispatchEvent(new Event("workspace-created"));
    } catch (error) {
      console.error(error);
      message.error(
        error instanceof Error ? error.message : "Failed to update workspace."
      );
    } finally {
      setSavingWorkspace(false);
    }
  };

  const confirmDeleteWorkspace = () => {
    if (!workspace) {
      return;
    }

    Modal.confirm({
      title: "Delete this workspace?",
      content:
        "This action cannot be undone. Projects and tasks in this workspace may be removed.",
      okText: "Delete",
      okType: "danger",
      cancelText: "Cancel",
      onOk: async () => {
        try {
          await deleteWorkspace(workspace.id);
          message.success("Workspace deleted.");
          setSettingsOpen(false);
          window.dispatchEvent(new Event("workspace-created"));
          navigate("/workspace", { replace: true });
        } catch (error) {
          console.error(error);
          message.error(
            error instanceof Error
              ? error.message
              : "Failed to delete workspace."
          );
          throw error;
        }
      },
    });
  };

  const confirmDeleteProject = (project: Project) => {
    Modal.confirm({
      title: "Delete this project?",
      content: `“${project.name}” and all of its tasks will be permanently deleted.`,
      okText: "Delete",
      okType: "danger",
      cancelText: "Cancel",
      onOk: async () => {
        try {
          await deleteProject(project.id);
          setProjects((current) =>
            current.filter((item) => item.project.id !== project.id)
          );
          message.success("Project deleted.");
          window.dispatchEvent(new Event("project-created"));
        } catch (error) {
          console.error(error);
          message.error(
            error instanceof Error ? error.message : "Failed to delete project."
          );
          throw error;
        }
      },
    });
  };

  if (loading) {
    return (
      <div className={styles.page}>
        <Skeleton active paragraph={{ rows: 10 }} />
      </div>
    );
  }

  return (
    <div className={styles.page}>
      {!workspace ? (
        <>
          <section className={styles.emptyWorkspace}>
            <h1>You have no workspace now</h1>
            <p>Create a workspace to start organizing projects and tasks.</p>
            <Button
              type="primary"
              icon={<PlusCircleFilled />}
              onClick={() => setWorkspaceModalOpen(true)}
            >
              Create workspace
            </Button>
          </section>

          <WorkspaceModal
            open={workspaceModalOpen}
            loading={creatingWorkspace}
            form={workspaceForm}
            onCancel={() => setWorkspaceModalOpen(false)}
            onFinish={handleCreateWorkspace}
          />
        </>
      ) : null}

      {workspace ? (
        <>
      <header className={styles.header}>
        <div className={styles.headerContent}>
          <div>
            <h1>{workspace?.name ?? "Personal Workspace"}</h1>
            <p>
              {workspace.description ||
                "Manage all projects in your personal workspace."}
            </p>
          </div>
          <div className={styles.headerActions}>
            <Button
              icon={<TeamOutlined />}
              onClick={() => setMemberModalOpen(true)}
            >
              Manage members
            </Button>
            <Button icon={<SettingOutlined />} onClick={openWorkspaceSettings}>
              Settings
            </Button>
          </div>

        </div>


      </header>

      <section className={styles.statsGrid}>
        <StatCard
          icon={<ThunderboltFilled />}
          tone="purple"
          value={stats.totalProjects}
          label="Total Projects"
        />
        <StatCard
          icon={<CheckSquareOutlined />}
          tone="green"
          value={stats.totalTasks}
          label="Total Tasks"
        />
        <StatCard
          icon={<CalendarOutlined />}
          tone="violet"
          value={stats.completed}
          label="Completed"
        />
        <StatCard
          icon={<TeamOutlined />}
          tone="orange"
          value={stats.teamMembers}
          label="Team Members"
        />
      </section>

      <section className={styles.projectGrid}>
        {projects.map((projectView, index) => (
          <ProjectCard
            key={projectView.project.id}
            view={projectView}
            color={accentColors[index % accentColors.length]}
            onDelete={confirmDeleteProject}
            onManageLabels={setLabelProject}
            onOpen={(project) => navigate(`/projects/${project.id}/overview`)}
          />
        ))}

        <button
          className={styles.createCard}
          type="button"
          onClick={() => setModalOpen(true)}
        >
          <span>
            <PlusCircleFilled />
          </span>
          <strong>Create Project</strong>
        </button>
      </section>

      <ProjectLabelManagerModal
        key={labelProject?.id ?? "label-manager"}
        onClose={() => setLabelProject(null)}
        open={Boolean(labelProject)}
        project={labelProject}
      />

      <MemberManagementModal
        currentUserRole={workspace.currentUserRole ?? workspace.role}
        onChanged={refreshWorkspaceMembers}
        onClose={() => setMemberModalOpen(false)}
        open={memberModalOpen}
        projectMemberUserIds={Array.from(
          new Set(
            projects.flatMap((item) =>
              item.members.map((member) => member.userId)
            )
          )
        )}
        scope="workspace"
        workspaceId={workspace.id}
      />

      <Modal
        title="Create project"
        open={modalOpen}
        okText="Create"
        confirmLoading={creating}
        onCancel={() => setModalOpen(false)}
        onOk={() => form.submit()}
      >
        <Form
          form={form}
          layout="vertical"
          requiredMark={false}
          onFinish={handleCreateProject}
        >
          <Form.Item
            label="Project name"
            name="name"
            rules={[{ required: true, message: "Please enter a project name" }]}
          >
            <Input
              placeholder="Frontend Redesign"
              onBlur={(event) => {
                if (!form.getFieldValue("identifier")) {
                  form.setFieldValue(
                    "identifier",
                    projectIdentifierFromName(event.target.value)
                  );
                }
              }}
            />
          </Form.Item>

          <Form.Item
            label="Identifier"
            name="identifier"
            rules={[{ required: true, message: "Please enter an identifier" }]}
          >
            <Input placeholder="FE" maxLength={12} />
          </Form.Item>

          <Form.Item label="Description" name="description">
            <Input.TextArea
              rows={3}
              placeholder="What is this project about?"
            />
          </Form.Item>
        </Form>
      </Modal>

      <Modal
        centered
        className={styles.workspaceDialog}
        title={
          <WorkspaceModalTitle
            icon={<SettingOutlined />}
            title="Workspace Settings"
            subtitle="Update the name and description shown across your workspace."
            tone="purple"
          />
        }
        open={settingsOpen}
        okText="Save Changes"
        confirmLoading={savingWorkspace}
        onCancel={() => {
          setSettingsOpen(false);
          settingsForm.resetFields();
        }}
        onOk={() => settingsForm.submit()}
      >
        <Form
          className={styles.workspaceDialogForm}
          form={settingsForm}
          layout="vertical"
          requiredMark={false}
          onFinish={handleUpdateWorkspace}
        >
          <Form.Item
            label="Workspace name"
            name="name"
            rules={[{ required: true, message: "Please enter a workspace name" }]}
          >
            <Input placeholder="Workspace name" />
          </Form.Item>

          <Form.Item label="Description" name="description">
            <Input.TextArea
              rows={3}
              placeholder="What will this workspace be used for?"
            />
          </Form.Item>
        </Form>

        <section className={styles.dangerZone}>
          <div>
            <strong>Danger Zone</strong>
            <p>Delete this workspace and its related project data.</p>
          </div>

          <Button danger icon={<DeleteOutlined />} onClick={confirmDeleteWorkspace}>
            Delete workspace
          </Button>
        </section>
      </Modal>

        </>
      ) : null}
    </div>
  );
}

function WorkspaceModal({
  open,
  loading,
  form,
  onCancel,
  onFinish,
}: {
  open: boolean;
  loading: boolean;
  form: ReturnType<typeof Form.useForm<WorkspaceForm>>[0];
  onCancel: () => void;
  onFinish: (values: WorkspaceForm) => void;
}) {
  return (
    <Modal
      centered
      className={styles.workspaceDialog}
      title={
        <WorkspaceModalTitle
          icon={<ThunderboltFilled />}
          title="Create Workspace"
          subtitle="Create a space for projects, tasks, and teammates."
          tone="green"
        />
      }
      open={open}
      okText="Create Workspace"
      confirmLoading={loading}
      onCancel={onCancel}
      onOk={() => form.submit()}
    >
      <Form
        className={styles.workspaceDialogForm}
        form={form}
        layout="vertical"
        requiredMark={false}
        onFinish={onFinish}
      >
        <Form.Item
          label="Workspace name"
          name="name"
          rules={[{ required: true, message: "Please enter a workspace name" }]}
        >
          <Input placeholder="Design Team" />
        </Form.Item>

        <Form.Item label="Description" name="description">
          <Input.TextArea
            rows={3}
            placeholder="What will this workspace be used for?"
          />
        </Form.Item>
      </Form>
    </Modal>
  );
}

function WorkspaceModalTitle({
  icon,
  title,
  subtitle,
  tone,
}: {
  icon: ReactNode;
  title: string;
  subtitle: string;
  tone: "purple" | "green";
}) {
  return (
    <div className={styles.workspaceDialogTitle}>
      <span className={styles[tone]}>{icon}</span>
      <div>
        <strong>{title}</strong>
        <small>{subtitle}</small>
      </div>
    </div>
  );
}

function StatCard({
  icon,
  value,
  label,
  tone,
}: {
  icon: ReactNode;
  value: number;
  label: string;
  tone: "purple" | "green" | "violet" | "orange";
}) {
  return (
    <div className={styles.statCard}>
      <span className={`${styles.statIcon} ${styles[tone]}`}>{icon}</span>
      <div>
        <strong>{value}</strong>
        <p>{label}</p>
      </div>
    </div>
  );
}

function ProjectCard({
  view,
  color,
  onDelete,
  onManageLabels,
  onOpen,
}: {
  view: ProjectView;
  color: string;
  onDelete: (project: Project) => void;
  onManageLabels: (project: Project) => void;
  onOpen: (project: Project) => void;
}) {
  const completed = view.issues.filter(
    (issue) => issue.state?.category === "COMPLETED"
  ).length;
  const progress = view.issues.length
    ? Math.round((completed / view.issues.length) * 100)
    : 0;
  const visibleMembers = view.members.slice(0, 3);

  return (
    <article className={styles.projectCard} style={{ borderTopColor: color }}>
      <div className={styles.cardHeader}>
        <div className={styles.cardTitle}>
          <span style={{ color, backgroundColor: `${color}1f` }}>
            <ProjectOutlined />
          </span>
          <h2>{view.project.name}</h2>
        </div>

        <div className={styles.cardHeaderActions}>
          <span className={styles.statusDot}>Active</span>
          <Dropdown
            menu={{
              items: [
                {
                  key: "labels",
                  icon: <TagsOutlined />,
                  label: "Label management",
                },
                { type: "divider" },
                {
                  key: "delete",
                  danger: true,
                  icon: <DeleteOutlined />,
                  label: "Delete project",
                },
              ],
              onClick: ({ key }) => {
                if (key === "labels") onManageLabels(view.project);
                if (key === "delete") onDelete(view.project);
              },
            }}
            placement="bottomRight"
            trigger={["click"]}
          >
            <button
              aria-label={`Settings for ${view.project.name}`}
              className={styles.settingsButton}
              onClick={(event) => event.stopPropagation()}
              type="button"
            >
              <SettingOutlined />
            </button>
          </Dropdown>
        </div>
      </div>

      <p className={styles.description}>
        {view.project.description || "No description yet."}
      </p>

      <div className={styles.progressBlock}>
        <div>
          <span>Progress</span>
          <strong>{progress}%</strong>
        </div>
        <div className={styles.progressTrack}>
          <span style={{ width: `${progress}%`, backgroundColor: color }} />
        </div>
      </div>

      <div className={styles.metaRow}>
        <span>
          <CheckSquareOutlined /> {completed}/{view.issues.length} tasks
        </span>
        <span>
          <CalendarOutlined /> {formatDate(view.project.createdAt)}
        </span>
      </div>

      <div className={styles.footerRow}>
        <div className={styles.avatarGroup}>
          {visibleMembers.map((member, index) => (
            <span key={member.id} style={{ backgroundColor: accentColors[index] }}>
              {initials(member.displayName || member.email)}
            </span>
          ))}
          <small>{view.members.length} members</small>
        </div>

        <Button
          type="text"
          className={styles.openButton}
          onClick={() => onOpen(view.project)}
        >
          Open <ArrowRightOutlined />
        </Button>
      </div>
    </article>
  );
}

/** Builds a 1–2 letter monogram from a name/email, or "LT" as a fallback. */
export function initials(value?: string) {
  if (!value) {
    return "LT";
  }

  return value
    .split(/[.\s@_-]+/)
    .filter(Boolean)
    .slice(0, 2)
    .map((part) => part[0]?.toUpperCase())
    .join("");
}

/** Formats a UTC timestamp as "Mon 1, 2026" in the browser locale, or "No date". */
export function formatDate(value?: string) {
  if (!value) {
    return "No date";
  }

  return new Intl.DateTimeFormat("en", {
    month: "short",
    day: "numeric",
    year: "numeric",
  }).format(parseUtcDate(value));
}

export default WorkspacePage;
