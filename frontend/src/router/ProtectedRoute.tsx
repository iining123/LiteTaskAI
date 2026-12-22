import { useEffect, useState } from "react";
import { Navigate, Outlet } from "react-router-dom";

import {
  getCurrentIdentity,
  getMyProfile,
} from "../api/userApi";

/**
 * Route guard for authenticated pages.
 *
 * If no token is stored the user is sent straight to /login. Otherwise the
 * token is verified against the backend; while the check runs nothing renders
 * (preventing a flash of protected UI) and a failed check clears the token and
 * redirects to login.
 */
function ProtectedRoute() {
  const token = localStorage.getItem("accessToken");
  const [checking, setChecking] = useState(Boolean(token));
  const [authenticated, setAuthenticated] = useState(false);

  useEffect(() => {
    let cancelled = false;

    const verifyToken = async () => {
      if (!token) {
        setChecking(false);
        setAuthenticated(false);
        return;
      }

      try {
        const identity = await getCurrentIdentity();

        try {
          const profile = await getMyProfile();
          const identityDisplayName = identity.displayName?.trim();
          const profileDisplayName = profile.displayName?.trim();

          if (
            identityDisplayName &&
            identityDisplayName !== profileDisplayName
          ) {
            // await updateMyProfile({ displayName: identityDisplayName });
          }
        } catch (profileError) {
          console.error("Profile display name sync failed:", profileError);
        }

        if (!cancelled) {
          setAuthenticated(true);
        }
      } catch (error) {
        console.error("Auth check failed:", error);
        localStorage.removeItem("accessToken");

        if (!cancelled) {
          setAuthenticated(false);
        }
      } finally {
        if (!cancelled) {
          setChecking(false);
        }
      }
    };

    void verifyToken();

    return () => {
      cancelled = true;
    };
  }, [token]);

  if (!token) {
    return <Navigate to="/login" replace />;
  }

  if (checking) {
    return null;
  }

  if (!authenticated) {
    return <Navigate to="/login" replace />;
  }

  return <Outlet />;
}

export default ProtectedRoute;
