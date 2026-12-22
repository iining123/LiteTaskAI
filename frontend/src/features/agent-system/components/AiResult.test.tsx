import { fireEvent, render, screen, within } from "@testing-library/react";
import { expect, it, vi } from "vitest";
import { initialRequestView, type AgentRunView, type RequestView } from "../state";
import AiResult from "./AiResult";

const error = { code: 50001, message: "The agent could not complete the analysis. Please try again." };

function run(id: string, status: AgentRunView["status"]): AgentRunView {
  return { agentRunId: id, agentId: "progress", title: id, renderer: "generic", status };
}

function failedView(): RequestView {
  return { ...initialRequestView, status: "FAILED", error, agentOrder: ["run-1"],
    agents: { "run-1": run("run-1", "FAILED") } };
}

it("puts a sole failed Agent's error inside the card without duplicating it below", () => {
  render(<AiResult view={failedView()} pending={false} />);
  const card = screen.getByRole("article");
  expect(within(card).getByRole("alert")).toHaveTextContent(error.message);
  expect(screen.getAllByRole("alert")).toHaveLength(1);
  expect(screen.queryByRole("region", { name: "AI answer" })).not.toBeInTheDocument();
});

it("keeps retry available inside the failed card and disabled while pending", () => {
  const onRetry = vi.fn();
  const { rerender } = render(<AiResult view={failedView()} pending={false} onRetry={onRetry} />);
  const retry = within(screen.getByRole("article")).getByRole("button", { name: /Retry/ });
  fireEvent.click(retry);
  expect(onRetry).toHaveBeenCalledTimes(1);
  rerender(<AiResult view={failedView()} pending onRetry={onRetry} />);
  expect(retry).toBeDisabled();
  fireEvent.click(retry);
  expect(onRetry).toHaveBeenCalledTimes(1);
});

it("keeps errors before any Agent starts at request level with retry", () => {
  const onRetry = vi.fn();
  render(<AiResult view={{ ...initialRequestView, status: "FAILED", error }} pending={false} onRetry={onRetry} />);
  expect(screen.queryByRole("article")).not.toBeInTheDocument();
  expect(screen.getByRole("alert")).toHaveTextContent(error.message);
  fireEvent.click(screen.getByRole("button", { name: /Retry/ }));
  expect(onRetry).toHaveBeenCalledOnce();
});

it("does not attribute a multi-Agent request error to one card and keeps the answer below the panel", () => {
  const view: RequestView = { ...failedView(), agentOrder: ["run-1", "run-2"],
    agents: { "run-1": run("run-1", "FAILED"), "run-2": run("run-2", "SUCCEEDED") },
    answer: "Available combined output." };
  render(<AiResult view={view} pending={false} />);
  const alert = screen.getByRole("alert");
  expect(alert.closest("article")).toBeNull();
  for (const card of screen.getAllByRole("article")) {
    expect(within(card).queryByRole("alert")).not.toBeInTheDocument();
  }
  const panel = screen.getByRole("region", { name: "Agent analysis" });
  const answer = screen.getByRole("region", { name: "AI answer" });
  // Aggregated output remains a separate section after the Agent panel.
  expect(panel.compareDocumentPosition(answer) & Node.DOCUMENT_POSITION_FOLLOWING).toBeTruthy();
  expect(within(answer).getByText("Available combined output.")).toBeVisible();
});

it("keeps synthesis errors outside a successfully completed Agent", () => {
  const view: RequestView = { ...failedView(), agents: { "run-1": run("run-1", "SUCCEEDED") },
    error: { code: 50201, message: "Combined answer unavailable." } };
  render(<AiResult view={view} pending={false} />);
  expect(screen.getByRole("alert").closest("article")).toBeNull();
  expect(screen.getByRole("alert")).toHaveTextContent("Combined answer unavailable.");
  expect(within(screen.getByRole("article")).getByText("Completed")).toBeVisible();
});

it("does not move a request error into a partial Agent", () => {
  const view: RequestView = { ...failedView(), agents: { "run-1": run("run-1", "PARTIAL") } };
  render(<AiResult view={view} pending={false} />);
  expect(screen.getByRole("alert").closest("article")).toBeNull();
  expect(within(screen.getByRole("article")).getByText("Partially completed")).toBeVisible();
});

it("retains a request error if the ordered card is missing", () => {
  render(<AiResult view={{ ...failedView(), agents: {} }} pending={false} />);
  expect(screen.queryByRole("article")).not.toBeInTheDocument();
  expect(screen.getByRole("alert")).toHaveTextContent(error.message);
});

it("does not fabricate a failure reason when no request error is supplied", () => {
  render(<AiResult view={{ ...failedView(), error: undefined }} pending={false} />);
  expect(within(screen.getByRole("article")).getByText("Failed")).toBeVisible();
  expect(screen.queryByRole("alert")).not.toBeInTheDocument();
});
