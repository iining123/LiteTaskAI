/* eslint-disable react-refresh/only-export-components -- pure helpers are exported for unit tests */
import { useCallback, useEffect, useMemo, useRef, useState } from "react";
import { Button, Form, Input, Modal, Upload, message } from "antd";
import {
  CheckSquareOutlined,
  BarChartOutlined,
  InboxOutlined,
  LogoutOutlined,
  PlusOutlined,
  RobotOutlined,
  SettingOutlined,
  ThunderboltFilled,
  UploadOutlined,
} from "@ant-design/icons";
import { NavLink, useLocation, useNavigate, useParams } from "react-router-dom";

import { API_BASE_URL, API_ORIGIN } from "../../config/api";
import { getCurrentUser } from "../../api/authApi";
import {
  getUnreadNotificationCount,
  NOTIFICATION_UNREAD_COUNT_EVENT,
} from "../../api/notificationApi";
import {
  getMyProfile,
  updateMyProfile,
  uploadAvatar,
  type UpdateMyProfileParams,
  type UserProfile,
} from "../../api/userApi";
import { listProjectIssues } from "../../api/issueApi";
import {
  createProject,
  getProjectDetail,
  listWorkspaceProjects,
  type Project,
} from "../../api/projectApi";
import {
  createWorkspace,
  listWorkspaces,
  type Workspace,
} from "../../api/workspaceApi";
import styles from "./Sidebar.module.css";

/**
 * Left-hand navigation sidebar: lists workspaces and their projects, hosts the
 * create-workspace / create-project flows, the user's profile dialog (with
 * avatar upload), and sign-out. Picks up unread-notification counts to badge
 * the inbox link.
 */

type CurrentUser = {
  userId?: string;
  email?: string;
  displayName?: string;
  status?: string;
  avatarFileId?: string;
  avatarUrl?: string;
  timezone?: string;
  locale?: string;
};

type ProjectItem = {
  id: string;
  name: string;
  count: number;
  color: string;
};

type WorkspaceForm = {
  name: string;
  description?: string;
};

type ProjectForm = {
  name: string;
  identifier: string;
  description?: string;
};

type ProfileForm = UpdateMyProfileParams & {
  description?: string;
};

const projectColors = ["#6366f1", "#35c983", "#f59e0b", "#ef4444"];

/**
 * Derives a project identifier from its name (first letter of each word,
 * uppercased, ≤6 chars) plus a random 2-digit suffix; falls back to `PRJ`.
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

/**
 * Normalises an avatar URL for direct rendering: blob/data/http(s) URLs pass
 * through, `/api/...` paths are prefixed with the origin, and other absolute
 * paths are treated as relative to the API base.
 */
export function resolveAvatarUrl(url?: string) {
  if (!url || url === "string") {
    return "";
  }

  if (
    url.startsWith("blob:") ||
    url.startsWith("data:") ||
    url.startsWith("http://") ||
    url.startsWith("https://")
  ) {
    return url;
  }

  if (url.startsWith("/api/")) {
    return `${API_ORIGIN}${url}`;
  }

  if (url.startsWith("/")) {
    return `${API_BASE_URL}${url}`;
  }

  return url;
}

/**
 * Fetches an avatar as a local blob URL so it renders without CORS issues.
 * Rewrites the legacy `/api/v1/files/download/<id>` shape to the current
 * download endpoint, and resolves relative paths against the API origin.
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
      : `${API_ORIGIN}${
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

/** Derives a display initial (first letters of up to two words), falling back to `U`. */
export function initials(value: string) {
  return (
    value
      .split(/[.\s@_-]+/)
      .filter(Boolean)
      .slice(0, 2)
      .map((part) => part[0]?.toUpperCase())
      .join("") || "U"
  );
}

/** Renders the persistent sidebar navigation and its workspace/project modals. */
function Sidebar() {
  const navigate = useNavigate();
  const location = useLocation();
  const { workspaceId, projectId } = useParams();
  const userAreaRef = useRef<HTMLDivElement | null>(null);

  const [user, setUser] = useState<CurrentUser | null>(null);
  const [menuOpen, setMenuOpen] = useState(false);
  const [unreadNotificationCount, setUnreadNotificationCount] = useState(0);

  const [workspaces, setWorkspaces] = useState<Workspace[]>([]);
  const [projects, setProjects] = useState<ProjectItem[]>([]);
  const [projectWorkspaceId, setProjectWorkspaceId] = useState<string>();

  const [workspaceModalOpen, setWorkspaceModalOpen] = useState(false);
  const [creatingWorkspace, setCreatingWorkspace] = useState(false);
  const [projectModalOpen, setProjectModalOpen] = useState(false);
  const [creatingProject, setCreatingProject] = useState(false);

  const [workspaceForm] = Form.useForm<WorkspaceForm>();
  const [projectForm] = Form.useForm<ProjectForm>();

  const [profileForm] = Form.useForm<ProfileForm>();
  const [profileModalOpen, setProfileModalOpen] = useState(false);
  const [profileLoading, setProfileLoading] = useState(false);
  const [savingProfile, setSavingProfile] = useState(false);
  const [profile, setProfile] = useState<UserProfile | null>(null);
  const [profileTab, setProfileTab] = useState<"profile" | "security">(
    "profile"
  );

  const [uploadingAvatar, setUploadingAvatar] = useState(false);
  const [avatarPreviewUrl, setAvatarPreviewUrl] = useState("");
  const [avatarImageFailed, setAvatarImageFailed] = useState(false);
  const [profileAvatarImageFailed, setProfileAvatarImageFailed] =
    useState(false);

  useEffect(() => {
    let active = true;

    void getUnreadNotificationCount()
      .then(({ count }) => {
        if (active) {
          setUnreadNotificationCount(Math.max(0, count ?? 0));
        }
      })
      .catch(() => {
        if (active) {
          setUnreadNotificationCount(0);
        }
      });

    const handleUnreadCountChange = (event: Event) => {
      const count = (event as CustomEvent<number>).detail;
      if (Number.isFinite(count)) {
        setUnreadNotificationCount(Math.max(0, count));
      }
    };
    window.addEventListener(
      NOTIFICATION_UNREAD_COUNT_EVENT,
      handleUnreadCountChange
    );

    return () => {
      active = false;
      window.removeEventListener(
        NOTIFICATION_UNREAD_COUNT_EVENT,
        handleUnreadCountChange
      );
    };
  }, []);

  const activeWorkspaceId = useMemo(() => {
    if (workspaceId) {
      return workspaceId;
    }

    if (projectId) {
      return projectWorkspaceId;
    }

    return workspaces[0]?.id;
  }, [projectId, projectWorkspaceId, workspaceId, workspaces]);

  const highlightedWorkspaceId =
    workspaceId ?? (projectId ? projectWorkspaceId : undefined);

  const displayName = user?.displayName || "User";
  const email = user?.email || "";
  const avatarLetter = initials(displayName || email || "User").slice(0, 1);

  const profileDisplayName =
    profile?.displayName || user?.displayName || displayName || "User";

  const profileAvatarLetter = initials(
    profileDisplayName || email || "User"
  ).slice(0, 1);

  const resolvedUserAvatarUrl =
    !avatarImageFailed && user?.avatarUrl ? resolveAvatarUrl(user.avatarUrl) : "";

  const resolvedProfileAvatarUrl =
    !profileAvatarImageFailed && avatarPreviewUrl
      ? resolveAvatarUrl(avatarPreviewUrl)
      : "";

  const modalAvatarUrl = resolvedProfileAvatarUrl || resolvedUserAvatarUrl;

  const loadCurrentUser = async () => {
    try {
      const identity = (await getCurrentUser()) as unknown as CurrentUser;

      const token = localStorage.getItem("accessToken");

      const profileResponse = await fetch(
        `${API_BASE_URL}/users/me`,
        {
          headers: {
            Authorization: `Bearer ${token}`,
          },
        }
      );

      const profileJson = await profileResponse.json();

      if (!profileResponse.ok || profileJson.code !== 0) {
        throw new Error(profileJson.message || "Failed to load user profile.");
      }

      const myProfile = profileJson.data as UserProfile;

      let avatarUrl = myProfile.avatarUrl || identity.avatarUrl || "";

      if (avatarUrl) {
        try {
          avatarUrl = await loadAvatarBlobUrl(avatarUrl);
        } catch (avatarError) {
          console.error("Failed to load avatar image:", avatarError);
          avatarUrl = "";
        }
      }

      setProfile({
        ...myProfile,
        avatarUrl,
      });

      setUser({
        ...identity,
        displayName: myProfile.displayName || identity.displayName,
        avatarFileId: myProfile.avatarFileId || identity.avatarFileId,
        avatarUrl,
        timezone: myProfile.timezone || identity.timezone,
        locale: myProfile.locale || identity.locale,
      });

      setAvatarPreviewUrl(avatarUrl);
      setAvatarImageFailed(false);
      setProfileAvatarImageFailed(false);
    } catch (error) {
      console.error("get current user/profile failed:", error);
      message.error("Failed to load user profile.");
    }
  };

  // Stable loaders let effects subscribe without reloading on unrelated state changes.
  const loadWorkspaces = useCallback(async () => {
    try {
      const workspacePage = await listWorkspaces();
      setWorkspaces(workspacePage.items);

      if (location.pathname === "/workspace" && workspacePage.items.length > 0) {
        navigate(`/workspace/${workspacePage.items[0].id}`, {
          replace: true,
        });
      }
    } catch (error) {
      console.error("Failed to load sidebar workspaces:", error);
    }
  }, [location.pathname, navigate]);

  const loadProjects = useCallback(async () => {
    if (!activeWorkspaceId) {
      setProjects([]);
      return;
    }

    try {
      const projectPage = await listWorkspaceProjects(activeWorkspaceId);
      const projectItems = await Promise.all(
        projectPage.items.map(async (project: Project, index) => {
          const issuePage = await listProjectIssues(project.id);

          return {
            id: project.id,
            name: project.name,
            count: issuePage.total,
            color: projectColors[index % projectColors.length],
          };
        })
      );

      setProjects(projectItems);
    } catch (error) {
      console.error("Failed to load sidebar projects:", error);
      setProjects([]);
    }
  }, [activeWorkspaceId]);

  useEffect(() => {
    void loadCurrentUser();
  }, []);

  useEffect(() => {
    if (!projectId) {
      setProjectWorkspaceId(undefined);
      return;
    }

    let ignore = false;

    const loadProjectWorkspace = async () => {
      try {
        const project = await getProjectDetail(projectId);

        if (!ignore) {
          setProjectWorkspaceId(project.workspaceId);
        }
      } catch (error) {
        console.error("Failed to load active project workspace:", error);

        if (!ignore) {
          setProjectWorkspaceId(undefined);
        }
      }
    };

    void loadProjectWorkspace();

    return () => {
      ignore = true;
    };
  }, [projectId]);

  useEffect(() => {
    const handleClickOutside = (event: MouseEvent) => {
      if (!menuOpen) {
        return;
      }

      const target = event.target as Node;

      if (userAreaRef.current && !userAreaRef.current.contains(target)) {
        setMenuOpen(false);
      }
    };

    document.addEventListener("mousedown", handleClickOutside);

    return () => {
      document.removeEventListener("mousedown", handleClickOutside);
    };
  }, [menuOpen]);

  useEffect(() => {
    const handleWorkspaceCreated = () => {
      void loadWorkspaces();
    };

    void loadWorkspaces();
    window.addEventListener("workspace-created", handleWorkspaceCreated);

    return () => {
      window.removeEventListener("workspace-created", handleWorkspaceCreated);
    };
  }, [loadWorkspaces, projectId]);

  useEffect(() => {
    const handleProjectCreated = () => {
      void loadProjects();
    };

    void loadProjects();
    window.addEventListener("project-created", handleProjectCreated);

    return () => {
      window.removeEventListener("project-created", handleProjectCreated);
    };
  }, [loadProjects]);

  const handleCreateWorkspace = async (values: WorkspaceForm) => {
    try {
      setCreatingWorkspace(true);

      const createdWorkspace = await createWorkspace(values);

      message.success("Workspace created.");
      setWorkspaceModalOpen(false);
      workspaceForm.resetFields();

      await loadWorkspaces();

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

  const handleCreateProject = async (values: ProjectForm) => {
    if (!activeWorkspaceId) {
      message.warning("Create a workspace before adding projects.");
      return;
    }

    try {
      setCreatingProject(true);
      await createProject(activeWorkspaceId, {
        name: values.name,
        identifier: values.identifier.toUpperCase(),
        description: values.description,
      });

      message.success("Project created.");
      setProjectModalOpen(false);
      projectForm.resetFields();

      await loadProjects();

      window.dispatchEvent(new Event("project-created"));
    } catch (error) {
      console.error(error);
      message.error(
        error instanceof Error ? error.message : "Failed to create project."
      );
    } finally {
      setCreatingProject(false);
    }
  };

  // The external profile event must use the current user and form values.
  const handleOpenProfile = useCallback(async () => {
    setMenuOpen(false);
    setProfileModalOpen(true);
    setProfileTab("profile");
    setProfileAvatarImageFailed(false);

    profileForm.setFieldsValue({
      displayName: user?.displayName,
      avatarFileId: user?.avatarFileId,
      timezone: user?.timezone,
      locale: user?.locale,
      description: "",
    });

    setAvatarPreviewUrl(user?.avatarUrl || "");

    try {
      setProfileLoading(true);

      const myProfile = await getMyProfile();

      let nextAvatarUrl = user?.avatarUrl || myProfile.avatarUrl || "";

      if (nextAvatarUrl && !nextAvatarUrl.startsWith("blob:")) {
        try {
          nextAvatarUrl = await loadAvatarBlobUrl(nextAvatarUrl);
        } catch (avatarError) {
          console.error("Failed to load profile avatar:", avatarError);
          nextAvatarUrl = "";
        }
      }

      setProfile({
        ...myProfile,
        avatarUrl: nextAvatarUrl,
      });

      setAvatarPreviewUrl(nextAvatarUrl);

      profileForm.setFieldsValue({
        displayName: myProfile.displayName || user?.displayName,
        avatarFileId: myProfile.avatarFileId || user?.avatarFileId,
        timezone: myProfile.timezone || user?.timezone || "Australia/Sydney",
        locale: myProfile.locale || user?.locale || "AU",
        description: "",
      });

      setUser((prev) => ({
        ...(prev ?? {}),
        displayName: myProfile.displayName || prev?.displayName,
        avatarFileId: myProfile.avatarFileId || prev?.avatarFileId,
        avatarUrl: nextAvatarUrl || prev?.avatarUrl,
        timezone: myProfile.timezone || prev?.timezone,
        locale: myProfile.locale || prev?.locale,
      }));
    } catch (error) {
      console.error("Failed to load profile:", error);
      message.error(
        error instanceof Error ? error.message : "Failed to load profile."
      );
    } finally {
      setProfileLoading(false);
    }
  }, [profileForm, user]);

  useEffect(() => {
    const handleOpenProfileFromOutside = () => {
      void handleOpenProfile();
    };

    window.addEventListener("open-profile-modal", handleOpenProfileFromOutside);

    return () => {
      window.removeEventListener(
        "open-profile-modal",
        handleOpenProfileFromOutside
      );
    };
  }, [handleOpenProfile]);

  const handleAvatarUpload = async (file: File) => {
    const maxSizeBytes = 1024 * 1024;

    if (!file.type.startsWith("image/")) {
      message.error("Please upload an image file.");
      return false;
    }

    if (file.size > maxSizeBytes) {
      message.error("Avatar image must be smaller than 1MB.");
      return false;
    }

    try {
      setUploadingAvatar(true);

      const uploaded = await uploadAvatar(file);
      const localPreviewUrl = URL.createObjectURL(file);

      profileForm.setFieldValue("avatarFileId", uploaded.fileId);
      setAvatarPreviewUrl(localPreviewUrl);
      setProfileAvatarImageFailed(false);
      setAvatarImageFailed(false);

      setProfile((prev) =>
        prev
          ? {
              ...prev,
              avatarFileId: uploaded.fileId,
              avatarUrl: localPreviewUrl,
            }
          : {
              userId: user?.userId || "",
              displayName: user?.displayName,
              avatarFileId: uploaded.fileId,
              avatarUrl: localPreviewUrl,
              timezone: user?.timezone,
              locale: user?.locale,
            }
      );

      message.success("Avatar uploaded. Click Save Profile to use it.");
    } catch (error) {
      console.error("Failed to upload avatar:", error);
      message.error(
        error instanceof Error ? error.message : "Failed to upload avatar."
      );
    } finally {
      setUploadingAvatar(false);
    }

    return false;
  };

  const handleSaveProfile = async () => {
    try {
      const values = await profileForm.validateFields();

      setSavingProfile(true);

      const payload: UpdateMyProfileParams = {
        displayName: values.displayName?.trim(),
        avatarFileId: values.avatarFileId?.trim() || undefined,
        timezone:
          values.timezone?.trim() ||
          profile?.timezone ||
          user?.timezone ||
          "Australia/Sydney",
        locale: values.locale?.trim() || profile?.locale || user?.locale || "AU",
      };

      await updateMyProfile(payload);

      const token = localStorage.getItem("accessToken");

      const profileResponse = await fetch(
        `${API_BASE_URL}/users/me`,
        {
          headers: {
            Authorization: `Bearer ${token}`,
          },
        }
      );

      const profileJson = await profileResponse.json();

      if (!profileResponse.ok || profileJson.code !== 0) {
        throw new Error(profileJson.message || "Failed to reload profile.");
      }

      const updatedProfile = profileJson.data as UserProfile;

      let nextAvatarUrl =
        avatarPreviewUrl || updatedProfile.avatarUrl || user?.avatarUrl || "";

      if (nextAvatarUrl && !nextAvatarUrl.startsWith("blob:")) {
        try {
          nextAvatarUrl = await loadAvatarBlobUrl(nextAvatarUrl);
        } catch (avatarError) {
          console.error("Failed to load saved avatar:", avatarError);
          nextAvatarUrl = "";
        }
      }

      setProfile({
        ...updatedProfile,
        avatarUrl: nextAvatarUrl,
      });

      setUser((prev) => ({
        ...(prev ?? {}),
        displayName: updatedProfile.displayName || payload.displayName,
        avatarFileId: updatedProfile.avatarFileId || payload.avatarFileId,
        avatarUrl: nextAvatarUrl || prev?.avatarUrl,
        timezone: updatedProfile.timezone || payload.timezone,
        locale: updatedProfile.locale || payload.locale,
      }));

      setAvatarPreviewUrl(nextAvatarUrl);
      setAvatarImageFailed(false);
      setProfileAvatarImageFailed(false);

      message.success("Profile saved.");
      setProfileModalOpen(false);
    } catch (error) {
      if (typeof error === "object" && error && "errorFields" in error) {
        return;
      }

      console.error("Failed to save profile:", error);
      message.error(
        error instanceof Error ? error.message : "Failed to save profile."
      );
    } finally {
      setSavingProfile(false);
    }
  };

  const handleOpenSettings = () => {
    setMenuOpen(false);
    message.info("Settings is not available yet.");
  };

  const handleSignOut = () => {
    localStorage.removeItem("accessToken");
    navigate("/login", { replace: true });
  };

  return (
    <aside className={styles.sidebar}>
      <div className={styles.sidebarTop}>
        <div className={styles.logoRow}>
          <div className={styles.logoIcon}>
            <ThunderboltFilled />
          </div>

          <div className={styles.logoText}>LiteTask AI</div>
          <span className={styles.betaTag}>beta</span>
        </div>

        <nav className={styles.navSection}>
          <div className={styles.sectionHeader}>WORK</div>
          <NavLink
            to="/inbox"
            aria-label="Inbox"
            title="Inbox"
            className={({ isActive }) =>
              `${styles.navItem} ${isActive ? styles.active : ""}`
            }
          >
            <InboxOutlined />
            <span>Inbox</span>
            {unreadNotificationCount > 0 ? (
              <span className={styles.navBadge}>
                {unreadNotificationCount > 99 ? "99+" : unreadNotificationCount}
              </span>
            ) : null}
          </NavLink>

          <NavLink
            to="/my-tasks"
            aria-label="My Tasks"
            title="My Tasks"
            className={({ isActive }) =>
              `${styles.navItem} ${isActive ? styles.active : ""}`
            }
          >
            <CheckSquareOutlined />
            <span>My Tasks</span>
          </NavLink>

          <div className={styles.sectionHeader}>AI</div>
          <NavLink
            to="/ai-assistant"
            aria-label="AI Assistant"
            title="AI Assistant"
            className={({ isActive }) =>
              `${styles.navItem} ${isActive ? styles.active : ""}`
            }
          >
            <RobotOutlined />
            <span>AI Assistant</span>
          </NavLink>
          <NavLink to="/ai-usage" aria-label="AI Usage" title="AI Usage" className={({ isActive }) => `${styles.navItem} ${isActive ? styles.active : ""}`}>
            <BarChartOutlined /><span>AI Usage</span>
          </NavLink>
        </nav>

        <div className={styles.divider} />

        <div className={styles.sectionHeader}>
          <span>WORKSPACE</span>
          <button
            className={styles.sectionAction}
            type="button"
            aria-label="Create workspace"
            onClick={() => setWorkspaceModalOpen(true)}
          >
            <PlusOutlined />
          </button>
        </div>

        <div className={styles.workspaceList}>
          {workspaces.map((workspace) => (
            <NavLink
              key={workspace.id}
              aria-label={workspace.name}
              title={workspace.name}
              to={`/workspace/${workspace.id}`}
              onClick={() => setProjectWorkspaceId(undefined)}
              className={`${styles.workspaceItem} ${
                workspace.id === highlightedWorkspaceId
                  ? styles.workspaceActive
                  : ""
              }`}
            >
              <span className={styles.workspaceIcon}>
                {initials(workspace.name)}
              </span>
              <span>{workspace.name}</span>
              {workspace.id === highlightedWorkspaceId ? <i /> : null}
            </NavLink>
          ))}
          {workspaces.length === 0 ? (
            <span className={styles.emptyText}>No workspaces</span>
          ) : null}
        </div>

        <div className={styles.divider} />

        <div className={styles.sectionHeader}>
          <span>PROJECTS</span>
          <button
            className={styles.sectionAction}
            type="button"
            aria-label="Create project"
            onClick={() => setProjectModalOpen(true)}
          >
            <PlusOutlined />
          </button>
        </div>

        <div className={styles.projectList}>
          {projects.map((project) => (
            <NavLink
              to={`/projects/${project.id}/overview`}
              aria-label={project.name}
              title={project.name}
              className={() =>
                `${styles.projectItem} ${
                  project.id === projectId ? styles.active : ""
                }`
              }
              key={project.id}
            >
              <span className={styles.projectLeft}>
                <span
                  className={styles.projectDot}
                  style={{ backgroundColor: project.color }}
                />
                <span>{project.name}</span>
              </span>

              <span className={styles.projectCount}>{project.count}</span>
            </NavLink>
          ))}
          {projects.length === 0 ? (
            <span className={styles.emptyText}>No projects</span>
          ) : null}
        </div>
      </div>

      <div className={styles.userArea} ref={userAreaRef}>
        {menuOpen ? (
          <div className={styles.userPopover}>
            <button
              type="button"
              className={styles.popoverHeader}
              onClick={handleOpenProfile}
            >
              <div className={styles.popoverAvatar}>
                {resolvedUserAvatarUrl ? (
                  <img
                    src={resolvedUserAvatarUrl}
                    alt="avatar"
                    className={styles.avatarImage}
                    onError={() => setAvatarImageFailed(true)}
                  />
                ) : (
                  avatarLetter
                )}
              </div>

              <div className={styles.popoverName}>{displayName}</div>
              <div className={styles.popoverEmail}>{email}</div>
            </button>

            <div className={styles.popoverBody}>
              <button
                type="button"
                className={styles.popoverItem}
                onClick={handleOpenSettings}
              >
                <SettingOutlined />
                <span>Settings</span>
              </button>

              <div className={styles.popoverDivider} />

              <button
                type="button"
                className={styles.signOutButton}
                onClick={handleSignOut}
              >
                <LogoutOutlined />
                <span>Sign out</span>
              </button>
            </div>
          </div>
        ) : null}

        <div className={styles.userBox}>
          <button
            type="button"
            className={styles.avatar}
            onClick={() => setMenuOpen((prev) => !prev)}
          >
            {resolvedUserAvatarUrl ? (
              <img
                src={resolvedUserAvatarUrl}
                alt="avatar"
                className={styles.avatarImage}
                onError={() => setAvatarImageFailed(true)}
              />
            ) : (
              avatarLetter
            )}
          </button>

          <div
            className={styles.userInfo}
            onClick={() => setMenuOpen((prev) => !prev)}
          >
            <div className={styles.userName}>{displayName}</div>
            <div className={styles.userEmail}>{email}</div>
          </div>

          <SettingOutlined
            className={styles.userSetting}
            onClick={() => setMenuOpen((prev) => !prev)}
          />
        </div>
      </div>

      <Modal
        centered
        className={styles.workspaceDialog}
        title={
          <div className={styles.workspaceDialogTitle}>
            <span className={styles.green}>
              <ThunderboltFilled />
            </span>
            <div>
              <strong>Create Workspace</strong>
              <small>Create a space for projects, tasks, and teammates.</small>
            </div>
          </div>
        }
        open={workspaceModalOpen}
        okText="Create Workspace"
        confirmLoading={creatingWorkspace}
        onCancel={() => setWorkspaceModalOpen(false)}
        onOk={() => workspaceForm.submit()}
      >
        <Form
          className={styles.workspaceDialogForm}
          form={workspaceForm}
          layout="vertical"
          requiredMark={false}
          onFinish={handleCreateWorkspace}
        >
          <Form.Item
            label="Workspace name"
            name="name"
            rules={[
              { required: true, message: "Please enter a workspace name" },
            ]}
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

      <Modal
        title="Create project"
        open={projectModalOpen}
        okText="Create"
        confirmLoading={creatingProject}
        onCancel={() => setProjectModalOpen(false)}
        onOk={() => projectForm.submit()}
      >
        <Form
          form={projectForm}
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
                if (!projectForm.getFieldValue("identifier")) {
                  projectForm.setFieldValue(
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
        open={profileModalOpen}
        footer={null}
        onCancel={() => setProfileModalOpen(false)}
        width={860}
        centered
        className={styles.profileModal}
        destroyOnClose={false}
      >
        <div className={styles.profileShell}>
          <aside className={styles.profileSidebar}>
            <div className={styles.profileSidebarHeader}>
              <div className={styles.profileSidebarAvatar}>
                {modalAvatarUrl ? (
                  <img
                    src={modalAvatarUrl}
                    alt="avatar"
                    className={styles.avatarImage}
                    onError={() => setProfileAvatarImageFailed(true)}
                  />
                ) : (
                  profileAvatarLetter
                )}
              </div>

              <div className={styles.profileSidebarIdentity}>
                <strong>{profileDisplayName}</strong>
                <span>{email}</span>
              </div>
            </div>

            <div className={styles.profileSidebarLabel}>YOUR PROFILE</div>

            <button
              type="button"
              className={`${styles.profileSidebarItem} ${
                profileTab === "profile" ? styles.profileSidebarItemActive : ""
              }`}
              onClick={() => setProfileTab("profile")}
            >
              Profile
            </button>

            <button
              type="button"
              className={`${styles.profileSidebarItem} ${
                profileTab === "security"
                  ? styles.profileSidebarItemActive
                  : ""
              }`}
              onClick={() => setProfileTab("security")}
            >
              Security
            </button>
          </aside>

          <section className={styles.profileContent}>
            <div className={styles.profileContentTop}>
              <div className={styles.profileEyebrow}>
                {profileTab.toUpperCase()}
              </div>

              <h2 className={styles.profileTitle}>
                {profileTab === "profile" ? "Profile" : "Security"}
              </h2>

              <p className={styles.profileSubtitle}>
                {profileTab === "profile"
                  ? "Manage your personal information and how others see you."
                  : "Security settings are not available yet."}
              </p>
            </div>

            {profileTab === "profile" ? (
              <Form
                form={profileForm}
                layout="vertical"
                requiredMark={false}
                disabled={profileLoading}
                className={styles.profileForm}
                onFinish={handleSaveProfile}
              >
                <section className={styles.profileCard}>
                  <h3 className={styles.profileSectionTitle}>Profile Photo</h3>

                  <div className={styles.profilePhotoRow}>
                    <div className={styles.profilePhotoPreview}>
                      {modalAvatarUrl ? (
                        <img
                          src={modalAvatarUrl}
                          alt="avatar"
                          className={styles.avatarImage}
                          onError={() => setProfileAvatarImageFailed(true)}
                        />
                      ) : (
                        profileAvatarLetter
                      )}
                    </div>

                    <div className={styles.profilePhotoActions}>
                      <Upload
                        accept="image/png,image/jpeg,image/jpg,image/webp,image/gif"
                        showUploadList={false}
                        beforeUpload={handleAvatarUpload}
                        disabled={uploadingAvatar || profileLoading}
                      >
                        <Button icon={<UploadOutlined />} loading={uploadingAvatar}>
                          Upload Avatar
                        </Button>
                      </Upload>

                      <span className={styles.profilePhotoHint}>
                        JPG, PNG or GIF · Max 1 MB
                      </span>
                    </div>
                  </div>

                  <Form.Item name="avatarFileId" hidden>
                    <Input />
                  </Form.Item>

                  <Form.Item name="timezone" hidden>
                    <Input />
                  </Form.Item>

                  <Form.Item name="locale" hidden>
                    <Input />
                  </Form.Item>
                </section>

                <section className={styles.profileCard}>
                  <h3 className={styles.profileSectionTitle}>Personal Info</h3>

                  <Form.Item
                    label="NAME"
                    name="displayName"
                    rules={[
                      { required: true, message: "Please enter your name" },
                    ]}
                  >
                    <Input placeholder="Enter your name" />
                  </Form.Item>

                  <Form.Item label="DESCRIPTION" name="description">
                    <Input.TextArea
                      rows={3}
                      placeholder="Write a short introduction or role description..."
                    />
                  </Form.Item>

                  <Form.Item label="EMAIL">
                    <Input value={email} disabled />
                  </Form.Item>
                </section>

                <section className={styles.profileCard}>
                  <h3 className={styles.profileSectionTitle}>Skills</h3>

                  <div className={styles.skillChips}>
                    <span className={styles.skillChip}>React</span>
                    <span className={styles.skillChip}>TypeScript</span>
                    <span className={styles.skillChip}>UI Design</span>
                    <span className={styles.skillChip}>Tailwind CSS</span>

                    <button type="button" className={styles.addSkillButton}>
                      + Add Skill
                    </button>
                  </div>
                </section>

                <div className={styles.profileFooter}>
                  <button
                    type="button"
                    className={styles.profileSaveButton}
                    onClick={() => profileForm.submit()}
                    disabled={savingProfile || profileLoading}
                  >
                    {savingProfile ? "Saving..." : "Save Profile"}
                  </button>
                </div>
              </Form>
            ) : (
              <section className={styles.profileCard}>
                <h3 className={styles.profileSectionTitle}>Security</h3>
                <p className={styles.securityPlaceholder}>
                  Security settings are not available yet.
                </p>
              </section>
            )}
          </section>
        </div>
      </Modal>
    </aside>
  );
}

export default Sidebar;
