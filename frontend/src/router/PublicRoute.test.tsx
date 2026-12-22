import { render, screen } from "@testing-library/react";
import { MemoryRouter, Route, Routes } from "react-router-dom";
import { beforeEach, describe, expect, it } from "vitest";

import PublicRoute from "./PublicRoute";

function renderAt(path: string) {
  return render(
    <MemoryRouter initialEntries={[path]}>
      <Routes>
        <Route element={<PublicRoute />}>
          <Route path="/login" element={<div>login-page</div>} />
        </Route>
        <Route path="/workspace" element={<div>workspace-page</div>} />
      </Routes>
    </MemoryRouter>
  );
}

describe("PublicRoute", () => {
  beforeEach(() => {
    localStorage.clear();
  });

  it("renders the public page when no token is stored", () => {
    renderAt("/login");

    expect(screen.getByText("login-page")).toBeInTheDocument();
  });

  it("redirects signed-in users to the workspace", () => {
    localStorage.setItem("accessToken", "tok-123");
    renderAt("/login");

    expect(screen.getByText("workspace-page")).toBeInTheDocument();
  });
});
