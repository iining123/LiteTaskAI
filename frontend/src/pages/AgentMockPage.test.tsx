import { act, fireEvent, render, screen, within } from "@testing-library/react";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import AgentMockPage from "./AgentMockPage";

beforeEach(() => { vi.useFakeTimers(); });
afterEach(() => { vi.useRealTimers(); vi.restoreAllMocks(); });

function card() {
  return within(screen.getByRole("article"));
}

function select(label: string) {
  fireEvent.click(screen.getByRole("radio", { name: label }));
}

describe("development mock preview", () => {
  it("starts with the real reading card and allows each successful stage to be inspected", () => {
    render(<AgentMockPage />);
    expect(card().getByText("Reading project tasks")).toBeVisible();
    expect(card().getByText("Running")).toBeVisible();
    select("Analyzing");
    expect(card().getByText("Analyzing results...")).toBeVisible();
    expect(card().queryByText("Reading project tasks")).not.toBeInTheDocument();
    expect(card().getByText("Running")).toBeVisible();
    select("Finished");
    expect(card().getByText("Completed")).toBeVisible();
    expect(card().queryByText("Analyzing results...")).not.toBeInTheDocument();
    expect(within(screen.getByRole("region", { name: "AI answer" }))
      .getByText("Six project tasks reviewed. One task is overdue.")).toBeVisible();
  });

  it("shows tool failure without prematurely failing the agent", () => {
    render(<AgentMockPage />);
    select("Tool failure");
    select("Analyzing");
    expect(card().getByText("Tool call failed; awaiting agent response...")).toBeVisible();
    expect(card().getByText("Running")).toBeVisible();
    select("Finished");
    expect(card().getByText("Partially completed")).toBeVisible();
    expect(card().getByText("Analysis results")).toBeVisible();
    expect(within(screen.getByRole("region", { name: "AI answer" }))
      .getByText("Project Demo workspace is available. Task progress could not be determined.")).toBeVisible();
    expect(screen.getByText("Some information is unavailable. Available results are shown.")).toBeVisible();
  });

  it("plays the sequence, pauses and resumes without skipping stages", () => {
    render(<AgentMockPage />);
    fireEvent.click(screen.getByRole("button", { name: "Play" }));
    act(() => { vi.advanceTimersByTime(3000); });
    expect(card().getByText("Analyzing results...")).toBeVisible();
    fireEvent.click(screen.getByRole("button", { name: "Pause" }));
    act(() => { vi.advanceTimersByTime(9000); });
    expect(card().getByText("Analyzing results...")).toBeVisible();
    fireEvent.click(screen.getByRole("button", { name: "Play" }));
    act(() => { vi.advanceTimersByTime(3000); });
    expect(card().getByText("Completed")).toBeVisible();
    expect(screen.getByRole("button", { name: "Play" })).toBeVisible();
  });

  it("reset cancels playback and leaves the initial reading state", () => {
    render(<AgentMockPage />);
    fireEvent.click(screen.getByRole("button", { name: "Play" }));
    act(() => { vi.advanceTimersByTime(3000); });
    fireEvent.click(screen.getByRole("button", { name: "Reset" }));
    act(() => { vi.advanceTimersByTime(9000); });
    expect(card().getByText("Reading project tasks")).toBeVisible();
  });

  it("manual phase selection cancels playback", () => {
    render(<AgentMockPage />);
    fireEvent.click(screen.getByRole("button", { name: "Play" }));
    select("Analyzing");
    act(() => { vi.advanceTimersByTime(9000); });
    expect(card().getByText("Analyzing results...")).toBeVisible();
    expect(screen.getByRole("button", { name: "Play" })).toBeVisible();
  });

  it("switching scenarios resets the sequence and cancels playback", () => {
    render(<AgentMockPage />);
    fireEvent.click(screen.getByRole("button", { name: "Play" }));
    act(() => { vi.advanceTimersByTime(3000); });
    select("Tool failure");
    act(() => { vi.advanceTimersByTime(9000); });
    expect(card().getByText("Reading project tasks")).toBeVisible();
    select("Analyzing");
    expect(card().getByText("Tool call failed; awaiting agent response...")).toBeVisible();
  });

  it("replays a completed scenario from the reading stage", () => {
    render(<AgentMockPage />);
    select("Finished");
    fireEvent.click(screen.getByRole("button", { name: "Play" }));
    expect(card().getByText("Reading project tasks")).toBeVisible();
    act(() => { vi.advanceTimersByTime(3000); });
    expect(card().getByText("Analyzing results...")).toBeVisible();
  });

  it("does not send backend requests or modify stored authentication", () => {
    const fetch = vi.spyOn(globalThis, "fetch");
    const send = vi.spyOn(XMLHttpRequest.prototype, "send");
    const setItem = vi.spyOn(Storage.prototype, "setItem");
    const removeItem = vi.spyOn(Storage.prototype, "removeItem");
    render(<AgentMockPage />);
    select("Finished");
    select("Tool failure");
    select("Finished");
    select("Agent failure");
    select("Finished");
    expect(fetch).not.toHaveBeenCalled();
    expect(send).not.toHaveBeenCalled();
    expect(setItem).not.toHaveBeenCalled();
    expect(removeItem).not.toHaveBeenCalled();
  });

  it("clears playback timers when the page unmounts", () => {
    const schedule = vi.spyOn(window, "setTimeout");
    const cancel = vi.spyOn(window, "clearTimeout");
    const { unmount } = render(<AgentMockPage />);
    fireEvent.click(screen.getByRole("button", { name: "Play" }));
    // Check our playback timer, not Ant Design's independent animation timers.
    const index = schedule.mock.calls.findLastIndex(([, delay]) => delay === 3000);
    expect(index).toBeGreaterThanOrEqual(0);
    const timer = schedule.mock.results[index].value;
    unmount();
    expect(cancel).toHaveBeenCalledWith(timer);
  });

  it("shows an agent failure with a readable error and no analysis results or answer", () => {
    render(<AgentMockPage />);
    select("Agent failure");
    select("Analyzing");
    expect(card().getByText("Tool call failed; awaiting agent response...")).toBeVisible();
    expect(card().getByText("Running")).toBeVisible();
    select("Finished");
    expect(card().getByText("Failed", { exact: true })).toBeVisible();
    expect(screen.getByRole("article")).toHaveAttribute("data-status", "FAILED");
    expect(card().getByRole("alert")).toHaveTextContent("The agent could not complete the analysis. Please try again.");
    expect(screen.getAllByRole("alert")).toHaveLength(1);
    expect(card().queryByText("Analysis results")).not.toBeInTheDocument();
    expect(screen.queryByRole("region", { name: "AI answer" })).not.toBeInTheDocument();
    expect(screen.queryByText("Some information is unavailable. Available results are shown.")).not.toBeInTheDocument();
  });

  it("plays the agent-failure scenario to a failed terminal state", () => {
    render(<AgentMockPage />);
    select("Agent failure");
    fireEvent.click(screen.getByRole("button", { name: "Play" }));
    act(() => { vi.advanceTimersByTime(3000); });
    expect(card().getByText("Running")).toBeVisible();
    act(() => { vi.advanceTimersByTime(3000); });
    expect(card().getByText("Failed", { exact: true })).toBeVisible();
    expect(screen.getByRole("button", { name: "Play" })).toBeVisible();
  });
});
