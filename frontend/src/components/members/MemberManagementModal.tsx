/* eslint-disable react-refresh/only-export-components -- pure helpers are exported for unit tests */
import { useMemo, useState } from "react";
import {
  Alert,
  Button,
  Empty,
  Input,
  Modal,
  Popconfirm,
  Select,
  Spin,
  Tag,
  message,
} from "antd";
import {
  DeleteOutlined,
  MailOutlined,
  SearchOutlined,
  UserAddOutlined,
} from "@ant-design/icons";

import {
  addProjectMember,
  listProjectMembers,
  removeProjectMember,
  updateProjectMemberRole,
  type ProjectRole,
} from "../../api/projectApi";
import {
  addWorkspaceMember,
  listWorkspaceMembers,
  removeWorkspaceMember,
  updateWorkspaceMemberRole,
  type WorkspaceMember,
  type WorkspaceRole,
} from "../../api/workspaceApi";
import { getCurrentIdentity } from "../../api/userApi";
import styles from "./MemberManagementModal.module.css";

/**
 * Member-management modal: search workspace users, add them to a workspace or
 * project, change their role, and remove members. Scope (`workspace` vs
 * `project`) drives which membership API and role list are used.
 */

type CommonProps = {
  open: boolean;
  onClose: () => void;
  onChanged?: () => void | Promise<void>;
};

type WorkspaceProps = CommonProps & {
  scope: "workspace";
  workspaceId: string;
  currentUserRole?: string;
  projectMemberUserIds?: string[];
};

type ProjectProps = CommonProps & {
  scope: "project";
  workspaceId: string;
  projectId: string;
  currentUserRole?: string;
};

type Props = WorkspaceProps | ProjectProps;

const workspaceRoles: { value: WorkspaceRole; label: string }[] = [
  { value: "OWNER", label: "Owner" },
  { value: "ADMIN", label: "Admin" },
  { value: "MEMBER", label: "Member" },
  { value: "VIEWER", label: "Viewer" },
];

const projectRoles: { value: ProjectRole; label: string }[] = [
  { value: "PROJECT_ADMIN", label: "Project admin" },
  { value: "DEVELOPER", label: "Developer" },
  { value: "VIEWER", label: "Viewer" },
];

/** Best available display name for a member (name, then email, then id). */
export function displayName(member: WorkspaceMember) {
  return member.displayName || member.email || member.userId;
}

/** Derives a display initial from a member's display name. */
function initials(member: WorkspaceMember) {
  return displayName(member)
    .split(/[.\s@_-]+/)
    .filter(Boolean)
    .slice(0, 2)
    .map((part) => part[0]?.toUpperCase())
    .join("");
}

/** Modal managing workspace or project membership and roles. */
export default function MemberManagementModal(props: Props) {
  const [members, setMembers] = useState<WorkspaceMember[]>([]);
  const [workspaceCandidates, setWorkspaceCandidates] = useState<
    WorkspaceMember[]
  >([]);
  const [keyword, setKeyword] = useState("");
  const [email, setEmail] = useState("");
  const [selectedUserId, setSelectedUserId] = useState<string>();
  const [workspaceRole, setWorkspaceRole] =
    useState<WorkspaceRole>("MEMBER");
  const [projectRole, setProjectRole] = useState<ProjectRole>("DEVELOPER");
  const [loading, setLoading] = useState(false);
  const [submitting, setSubmitting] = useState(false);
  const [changingMemberId, setChangingMemberId] = useState<string>();
  const [currentUserId, setCurrentUserId] = useState<string>();

  const canManage =
    props.scope === "workspace"
      ? props.currentUserRole === "OWNER" || props.currentUserRole === "ADMIN"
      : props.currentUserRole === "PROJECT_ADMIN";

  const loadMembers = async (search = keyword) => {
    try {
      setLoading(true);
      if (props.scope === "workspace") {
        const page = await listWorkspaceMembers(props.workspaceId, {
          page: 1,
          size: 100,
          keyword: search.trim() || undefined,
        });
        setMembers(page.items);
      } else {
        const [projectPage, workspacePage] = await Promise.all([
          listProjectMembers(props.projectId, {
            page: 1,
            size: 100,
            keyword: search.trim() || undefined,
          }),
          listWorkspaceMembers(props.workspaceId, { page: 1, size: 100 }),
        ]);
        setMembers(projectPage.items);
        setWorkspaceCandidates(workspacePage.items);
      }
    } catch (error) {
      console.error(error);
      message.error(
        error instanceof Error ? error.message : "Failed to load members."
      );
    } finally {
      setLoading(false);
    }
  };

  const handleOpenChange = (open: boolean) => {
    if (!open) return;
    setKeyword("");
    setEmail("");
    setSelectedUserId(undefined);
    void loadMembers("");
    void getCurrentIdentity()
      .then((identity) => setCurrentUserId(identity.userId))
      .catch((error) => console.error("Failed to load current user:", error));
  };

  const candidateOptions = useMemo(() => {
    const projectUserIds = new Set(members.map((member) => member.userId));
    return workspaceCandidates
      .filter((member) => !projectUserIds.has(member.userId))
      .map((member) => ({
        value: member.userId,
        label: `${displayName(member)}${
          member.email && member.displayName ? ` (${member.email})` : ""
        }`,
      }));
  }, [members, workspaceCandidates]);

  const notifyChanged = async () => {
    await loadMembers("");
    await props.onChanged?.();
  };

  const handleAdd = async () => {
    try {
      setSubmitting(true);
      if (props.scope === "workspace") {
        const normalizedEmail = email.trim().toLowerCase();
        if (!normalizedEmail) {
          message.warning("Enter the registered user's email address.");
          return;
        }
        await addWorkspaceMember(props.workspaceId, {
          email: normalizedEmail,
          role: workspaceRole,
        });
        setEmail("");
      } else {
        if (!selectedUserId) {
          message.warning("Choose a workspace member.");
          return;
        }
        await addProjectMember(props.projectId, {
          userId: selectedUserId,
          role: projectRole,
        });
        setSelectedUserId(undefined);
      }
      message.success("Member added.");
      await notifyChanged();
    } catch (error) {
      console.error(error);
      message.error(
        error instanceof Error ? error.message : "Failed to add member."
      );
    } finally {
      setSubmitting(false);
    }
  };

  const handleRoleChange = async (member: WorkspaceMember, role: string) => {
    try {
      setChangingMemberId(member.id);
      if (props.scope === "workspace") {
        await updateWorkspaceMemberRole(
          props.workspaceId,
          member.id,
          role as WorkspaceRole
        );
      } else {
        await updateProjectMemberRole(
          props.projectId,
          member.id,
          role as ProjectRole
        );
      }
      message.success("Member role updated.");
      await notifyChanged();
    } catch (error) {
      console.error(error);
      message.error(
        error instanceof Error ? error.message : "Failed to update role."
      );
    } finally {
      setChangingMemberId(undefined);
    }
  };

  const handleRemove = async (member: WorkspaceMember) => {
    try {
      setChangingMemberId(member.id);
      if (props.scope === "workspace") {
        await removeWorkspaceMember(props.workspaceId, member.id);
      } else {
        await removeProjectMember(props.projectId, member.id);
      }
      message.success("Member removed.");
      await notifyChanged();
    } catch (error) {
      console.error(error);
      message.error(
        error instanceof Error ? error.message : "Failed to remove member."
      );
    } finally {
      setChangingMemberId(undefined);
    }
  };

  const roleOptions =
    props.scope === "workspace"
      ? props.currentUserRole === "OWNER"
        ? workspaceRoles
        : workspaceRoles.filter((role) => role.value !== "OWNER")
      : projectRoles;

  const workspaceOwnerCount = members.filter(
    (member) => member.role === "OWNER"
  ).length;

  return (
    <Modal
      className={styles.modal}
      afterOpenChange={handleOpenChange}
      destroyOnHidden
      footer={null}
      open={props.open}
      title={
        props.scope === "workspace"
          ? "Manage workspace members"
          : "Manage project members"
      }
      width={720}
      onCancel={props.onClose}
    >
      {!canManage ? (
        <Alert
          className={styles.notice}
          message="You can view members, but your current role cannot manage them."
          showIcon
          type="info"
        />
      ) : null}

      {canManage ? (
        <section className={styles.addPanel}>
          <div>
            <strong>
              {props.scope === "workspace"
                ? "Add a registered user"
                : "Add from workspace"}
            </strong>
            <small>
              {props.scope === "workspace"
                ? "Enter the exact email used for their account."
                : "Only workspace members who are not in this project are shown."}
            </small>
          </div>

          <div className={styles.addControls}>
            {props.scope === "workspace" ? (
              <Input
                prefix={<MailOutlined />}
                placeholder="member@example.com"
                type="email"
                value={email}
                onChange={(event) => setEmail(event.target.value)}
                onPressEnter={() => void handleAdd()}
              />
            ) : (
              <Select
                showSearch
                filterOption={(input, option) =>
                  String(option?.label ?? "")
                    .toLowerCase()
                    .includes(input.toLowerCase())
                }
                options={candidateOptions}
                placeholder="Choose a workspace member"
                value={selectedUserId}
                onChange={setSelectedUserId}
              />
            )}

            <Select<string>
              options={roleOptions}
              value={props.scope === "workspace" ? workspaceRole : projectRole}
              onChange={(role) => {
                if (props.scope === "workspace") {
                  setWorkspaceRole(role as WorkspaceRole);
                } else {
                  setProjectRole(role as ProjectRole);
                }
              }}
            />

            <Button
              type="primary"
              icon={<UserAddOutlined />}
              loading={submitting}
              onClick={() => void handleAdd()}
            >
              Add
            </Button>
          </div>
        </section>
      ) : null}

      {props.scope === "workspace" && canManage ? (
        <div className={styles.noticeStack}>
          <Alert
            message="Your own Owner role and the last remaining Owner are protected from demotion."
            showIcon
            type="info"
          />
          <Alert
            message="Members who still belong to a project cannot be removed from the workspace. Remove them from every project first."
            showIcon
            type="warning"
          />
        </div>
      ) : null}

      <div className={styles.searchRow}>
        <Input
          allowClear
          prefix={<SearchOutlined />}
          placeholder="Search current members by name or email"
          value={keyword}
          onChange={(event) => setKeyword(event.target.value)}
          onPressEnter={() => void loadMembers()}
        />
        <Button onClick={() => void loadMembers()}>Search</Button>
      </div>

      <Spin spinning={loading}>
        <div className={styles.memberList}>
          {!loading && members.length === 0 ? (
            <Empty description="No members found" image={Empty.PRESENTED_IMAGE_SIMPLE} />
          ) : null}

          {members.map((member) => {
            const belongsToProject =
              props.scope === "workspace" &&
              props.projectMemberUserIds?.includes(member.userId);
            const isProtectedOwner =
              props.scope === "workspace" &&
              member.role === "OWNER" &&
              (!currentUserId ||
                member.userId === currentUserId ||
                workspaceOwnerCount <= 1);
            const canEditMember = !isProtectedOwner && !(
              props.scope === "workspace" &&
              props.currentUserRole === "ADMIN" &&
              member.role === "OWNER"
            );
            const canRemoveMember = canEditMember && !belongsToProject;

            return (
            <div className={styles.memberRow} key={member.id}>
              <span className={styles.avatar}>{initials(member)}</span>
              <div className={styles.identity}>
                <strong>{displayName(member)}</strong>
                {member.email && member.displayName ? (
                  <small>{member.email}</small>
                ) : null}
                {belongsToProject ? (
                  <small className={styles.projectMembership}>
                    In a project — remove there first
                  </small>
                ) : null}
              </div>

              {canManage ? (
                <Select<string>
                  className={styles.roleSelect}
                  disabled={!canEditMember}
                  loading={changingMemberId === member.id}
                  options={roleOptions}
                  value={member.role}
                  onChange={(role) => void handleRoleChange(member, role)}
                />
              ) : (
                <Tag>{member.role.replaceAll("_", " ")}</Tag>
              )}

              {canManage ? (
                <Popconfirm
                  title={`Remove ${displayName(member)}?`}
                  description={
                    props.scope === "workspace"
                      ? "This only removes the workspace membership."
                      : "They will lose access to this project."
                  }
                  okButtonProps={{ danger: true }}
                  okText="Remove"
                  onConfirm={() => handleRemove(member)}
                >
                  <Button
                    aria-label={`Remove ${displayName(member)}`}
                    danger
                    disabled={!canRemoveMember}
                    loading={changingMemberId === member.id}
                    title={
                      belongsToProject
                        ? "Remove this member from every project first"
                        : isProtectedOwner
                          ? "This Owner role is protected"
                          : undefined
                    }
                    type="text"
                    icon={<DeleteOutlined />}
                  />
                </Popconfirm>
              ) : null}
            </div>
            );
          })}
        </div>
      </Spin>
    </Modal>
  );
}
