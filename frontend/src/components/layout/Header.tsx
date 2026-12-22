import { Badge, Button } from "antd";
import { BellOutlined, RobotOutlined } from "@ant-design/icons";
import { useLocation, useNavigate } from "react-router-dom";
import { useEffect, useMemo, useState } from "react";

import {
  broadcastUnreadNotificationCount,
  getUnreadNotificationCount,
  NOTIFICATION_UNREAD_COUNT_EVENT,
} from "../../api/notificationApi";
import { getProjectDetail, type Project } from "../../api/projectApi";
import styles from "./Header.module.css";

/**
 * Page header: shows the title/subtitle for the active page (or the current
 * project on project routes) plus the AI-assist shortcut and the inbox bell
 * with its unread badge.
 */

const pageMeta = [
  {
    match: (pathname: string) => pathname.startsWith("/workspace"),
    title: "Workspace",
    subtitle: "Manage workspaces, projects, and project tasks.",
  },
  {
    match: (pathname: string) => pathname.startsWith("/board"),
    title: "Board",
    subtitle: "Move project issues through their workflow states.",
  },
  {
    match: (pathname: string) => pathname.startsWith("/my-tasks"),
    title: "My Tasks",
    subtitle: "Tasks assigned to you across all workspaces.",
  },
  {
    match: (pathname: string) => pathname.startsWith("/inbox"),
    title: "Inbox",
    subtitle: "Review updates, mentions, and notifications.",
  },
  {
    match: (pathname: string) => pathname.startsWith("/ai-assistant"),
    title: "AI Assistant",
    subtitle: "",
  },
  {
    match: (pathname: string) => pathname.startsWith("/ai-usage"),
    title: "AI Usage",
    subtitle: "",
  },
  {
    match: (pathname: string) => pathname.startsWith("/dashboard"),
    title: "Dashboard",
    subtitle: "Overview of recent workspace activity.",
  },
];

function Header() {
  const location = useLocation();
  const navigate = useNavigate();
  const [project, setProject] = useState<Project | null>(null);
  const [unreadNotificationCount, setUnreadNotificationCount] = useState(0);
  const projectId = useMemo(() => {
    const match = location.pathname.match(/^\/projects\/([^/]+)/);
    return match?.[1] ?? null;
  }, [location.pathname]);

  useEffect(() => {
    let cancelled = false;

    const loadProject = async () => {
      if (!projectId) {
        setProject(null);
        return;
      }

      try {
        const detail = await getProjectDetail(projectId);
        if (!cancelled) {
          setProject(detail);
        }
      } catch (error) {
        console.error("Failed to load header project:", error);
        if (!cancelled) {
          setProject(null);
        }
      }
    };

    void loadProject();

    return () => {
      cancelled = true;
    };
  }, [projectId]);

  useEffect(() => {
    let active = true;

    const loadUnreadCount = async () => {
      try {
        const { count } = await getUnreadNotificationCount();
        if (active) {
          const nextCount = Math.max(0, count ?? 0);
          setUnreadNotificationCount(nextCount);
          broadcastUnreadNotificationCount(nextCount);
        }
      } catch (error) {
        console.error("Failed to load unread notification count:", error);
      }
    };

    const handleUnreadCountChange = (event: Event) => {
      const count = (event as CustomEvent<number>).detail;
      if (Number.isFinite(count)) {
        setUnreadNotificationCount(Math.max(0, count));
      }
    };

    void loadUnreadCount();
    const refreshInterval = window.setInterval(
      () => void loadUnreadCount(),
      30_000
    );
    window.addEventListener(
      NOTIFICATION_UNREAD_COUNT_EVENT,
      handleUnreadCountChange
    );

    return () => {
      active = false;
      window.clearInterval(refreshInterval);
      window.removeEventListener(
        NOTIFICATION_UNREAD_COUNT_EVENT,
        handleUnreadCountChange
      );
    };
  }, [location.pathname]);

  const currentPage =
    pageMeta.find((item) => item.match(location.pathname)) ?? pageMeta[0];
  const isProjectPage = Boolean(projectId);
  const isAiPage = location.pathname === "/ai-assistant" || location.pathname === "/ai-usage";
  const projectTab = location.pathname.endsWith("/board")
    ? "Board"
    : "Overview";
  const title = isProjectPage ? project?.name ?? "Project" : currentPage.title;
  const subtitle = isProjectPage
    ? project?.description || `Project ${projectTab.toLowerCase()}`
    : currentPage.subtitle;

  return (
    <header className={`${styles.header} ${isAiPage ? styles.aiPage : ""}`}>
      <div>
        <h1 className={styles.pageTitle}>{title}</h1>
        <p className={styles.pageSubtitle}>{subtitle}</p>
      </div>

      <div className={styles.headerActions}>
        {!isAiPage && <Button
          className={styles.aiBtn}
          icon={<RobotOutlined />}
          onClick={() => navigate("/ai-assistant")}
        >
          AI Assist
        </Button>}

        <Badge
          count={unreadNotificationCount}
          overflowCount={99}
          size="small"
        >
          <Button
            aria-label={
              unreadNotificationCount > 0
                ? `Open inbox, ${unreadNotificationCount} unread notifications`
                : "Open inbox"
            }
            className={styles.notificationBtn}
            icon={<BellOutlined />}
            onClick={() => navigate("/inbox")}
          />
        </Badge>
      </div>
    </header>
  );
}

export default Header;
