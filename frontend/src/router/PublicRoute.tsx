import { Navigate, Outlet } from "react-router-dom";

/**
 * Route guard for public pages (login/register).
 * Users who are already signed in are bounced to the workspace instead.
 */
function PublicRoute() {
  const token = localStorage.getItem("accessToken");

  if (token) {
    return <Navigate to="/workspace" replace />;
  }

  return <Outlet />;
}

export default PublicRoute;
