import { render, screen } from "@testing-library/react";
import { afterEach, expect, it, vi } from "vitest";
import AiFailure from "./AiFailure";
import { billingClient } from "./api";
import { createBillingMock } from "./mockClient";
import { getProjectDetail } from "../../api/projectApi";

vi.mock("../../api/projectApi", () => ({ getProjectDetail: vi.fn() }));
afterEach(() => { vi.restoreAllMocks(); });
it.each([[40203, /individual token limit/], [42902, /too many AI requests/]] as const)("shows English refusal %s with trace", (code, text) => {
  render(<AiFailure code={code} message="server message" traceId="trace-rejection" />);
  expect(screen.getByText(text)).toBeInTheDocument(); expect(screen.getByText("trace-rejection")).toBeInTheDocument();
  expect(screen.getByRole("button", { name: "Copy trace ID" })).toBeInTheDocument();
});
it("loads the authoritative reset for quota exhaustion using the project's workspace", async () => {
  vi.mocked(getProjectDetail).mockResolvedValue({ id: "p", workspaceId: "w", name: "Project", identifier: "P", status: "ACTIVE" });
  const overview = await createBillingMock().overview("w");
  const load = vi.spyOn(billingClient, "overview").mockResolvedValue(overview);
  render(<AiFailure code={40201} message="Quota" projectId="p" />);
  expect(await screen.findByText(/Resets on .*Australia\/Sydney/)).toBeInTheDocument(); expect(load).toHaveBeenCalledWith("w");
});
it("keeps useful quota guidance if the reset lookup is unavailable", async () => {
  vi.mocked(getProjectDetail).mockRejectedValue(new Error("Unavailable"));
  render(<AiFailure code={40201} message="Quota" projectId="p" />);
  expect(screen.getByText(/Check AI Usage/)).toBeInTheDocument();
});
it("keeps useful quota guidance when no project is available", () => {
  render(<AiFailure code={40201} message="Quota" />);
  expect(screen.getByText(/Check AI Usage/)).toBeInTheDocument();
  expect(screen.queryByText(/undefined/)).not.toBeInTheDocument();
});
