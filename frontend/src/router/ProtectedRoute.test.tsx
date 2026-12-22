import { render, screen } from "@testing-library/react";
import { MemoryRouter, Route, Routes } from "react-router-dom";
import { beforeEach, describe, expect, it, vi } from "vitest";

import { getCurrentIdentity, getMyProfile } from "../api/userApi";
import ProtectedRoute from "./ProtectedRoute";

vi.mock("../api/userApi", () => ({
  getCurrentIdentity: vi.fn(),
  getMyProfile: vi.fn(),
}));

function renderProtected(initialEntry: string) {
  return render(
    <MemoryRouter initialEntries={[initialEntry]}>
      <Routes>
        <Route element={<ProtectedRoute />}>
          <Route path="/dashboard" element={<div>protected-page</div>} />
        </Route>
        <Route path="/login" element={<div>login-page</div>} />
      </Routes>
    </MemoryRouter>
  );
}

beforeEach(() => {
  localStorage.clear();
  vi.clearAllMocks();
});

describe("ProtectedRoute", () => {
  it("redirects to /login when no token is stored", () => {
    renderProtected("/dashboard");

    expect(screen.getByText("login-page")).toBeInTheDocument();
  });

  it("renders the protected outlet once the token verifies", async () => {
    localStorage.setItem("accessToken", "tok-ok");
    vi.mocked(getCurrentIdentity).mockResolvedValue({
      userId: "u-1",
      email: "a@example.com",
      displayName: "Alice",
    });
    vi.mocked(getMyProfile).mockResolvedValue({ userId: "u-1" });

    renderProtected("/dashboard");

    expect(await screen.findByText("protected-page")).toBeInTheDocument();
  });

  it("renders nothing while the token check is in flight", async () => {
    localStorage.setItem("accessToken", "tok-pending");
    let resolveIdentity!: (value: {
      userId: string;
      email: string;
    }) => void;
    vi.mocked(getCurrentIdentity).mockReturnValue(
      new Promise((resolve) => {
        resolveIdentity = resolve;
      })
    );

    renderProtected("/dashboard");

    expect(screen.queryByText("protected-page")).not.toBeInTheDocument();
    expect(screen.queryByText("login-page")).not.toBeInTheDocument();

    resolveIdentity({ userId: "u-1", email: "a@example.com" });
    expect(await screen.findByText("protected-page")).toBeInTheDocument();
  });

  it("clears the token and redirects to /login when verification fails", async () => {
    localStorage.setItem("accessToken", "tok-bad");
    vi.mocked(getCurrentIdentity).mockRejectedValue(new Error("expired"));
    vi.spyOn(console, "error").mockImplementation(() => undefined);

    renderProtected("/dashboard");

    expect(await screen.findByText("login-page")).toBeInTheDocument();
    expect(localStorage.getItem("accessToken")).toBeNull();
  });
});
