import { createBrowserRouter, Navigate } from "react-router-dom";

import AppLayout from "../components/layout/AppLayout";

import ProtectedRoute from "./ProtectedRoute";
import PublicRoute from "./PublicRoute";

import AIChatPage from "../pages/AIChatPage";
import AIUsagePage from "../pages/AIUsagePage";
import InboxPage from "../pages/InboxPage";
import LoginPage from "../pages/LoginPage";
import MyTaskPage from "../pages/MyTaskPage";
import ProjectDetailPage from "../pages/ProjectDetailPage";
import RegisterPage from "../pages/RegisterPage";
import WorkspacePage from "../pages/WorkspacePage";

/**
 * Application route table.
 *
 * Public auth pages are wrapped in {@link PublicRoute}; everything else sits
 * inside {@link ProtectedRoute} and the shared {@link AppLayout} shell. The
 * root, project shortcuts, and unknown paths all redirect to canonical URLs.
 */
export const router = createBrowserRouter([
  // Synthetic preview stays outside authentication and is removed from production builds.
  ...(import.meta.env.DEV ? [{
    path: "/__dev/billing-mock",
    lazy: async () => {
      const { default: Component } = await import("../pages/BillingMockPage");
      return { Component };
    },
  }, {
    path: "/__dev/agent-mock",
    lazy: async () => {
      const { default: Component } = await import("../pages/AgentMockPage");
      return { Component };
    },
  }] : []),
  {
    element: <PublicRoute />,
    children: [
      {
        path: "/login",
        element: <LoginPage />,
      },
      {
        path: "/register",
        element: <RegisterPage />,
      },
    ],
  },

  {
    element: <ProtectedRoute />,
    children: [
      {
        path: "/",
        element: <AppLayout />,
        children: [
          {
            index: true,
            element: <Navigate to="/workspace" replace />,
          },
          {
            path: "workspace",
            element: <WorkspacePage />,
          },
          {
            path: "workspace/:workspaceId",
            element: <WorkspacePage />,
          },
          {
            path: "projects/:projectId",
            element: <Navigate to="overview" replace />,
          },
          {
            path: "projects/:projectId/overview",
            element: <ProjectDetailPage tab="overview" />,
          },
          {
            path: "projects/:projectId/board",
            element: <ProjectDetailPage tab="board" />,
          },
          {
            path: "projects/:projectId/documents",
            element: <ProjectDetailPage tab="documents" />,
          },
          {
            path: "inbox",
            element: <InboxPage />,
          },
          {
            path: "my-tasks",
            element: <MyTaskPage />,
          },
          {
            path: "ai-assistant",
            element: <AIChatPage />,
          },
          {
            path: "ai-usage",
            element: <AIUsagePage />,
          },
        ],
      },
    ],
  },

  {
    path: "*",
    element: <Navigate to="/workspace" replace />,
  },
]);
