import { render, screen, within } from "@testing-library/react";
import { MemoryRouter } from "react-router-dom";
import { expect, it } from "vitest";
import { initialRequestView, type RequestView } from "../state";
import AnswerView from "./AnswerView";

function answer(text: string, extra: Partial<RequestView> = {}) {
  return { ...initialRequestView, answer: text, ...extra };
}

it("renders headings, emphasis and lists instead of raw Markdown markers", () => {
  render(<AnswerView view={answer("## Task Summary\n\n**Task:** Review API\n\n- Read tasks\n- Check deadlines\n\n1. Fix the blocker\n2. Retest")} />);
  expect(screen.getByRole("heading", { name: "Task Summary", level: 2 })).toBeVisible();
  expect(screen.getByText("Task:").tagName).toBe("STRONG");
  expect(screen.getAllByRole("listitem")).toHaveLength(4);
  expect(screen.queryByText("## Task Summary")).not.toBeInTheDocument();
});

it("supports GFM tables, strikethrough and read-only task lists", () => {
  render(<AnswerView view={answer("| Task | Status |\n| --- | --- |\n| API | Blocked |\n\n~~Old plan~~\n\n- [x] Read project\n- [ ] Resolve blocker")} />);
  const table = screen.getByRole("table");
  expect(within(table).getByRole("columnheader", { name: "Task" })).toBeVisible();
  expect(within(table).getByRole("cell", { name: "Blocked" })).toBeVisible();
  expect(screen.getByText("Old plan").tagName).toBe("DEL");
  const checks = screen.getAllByRole("checkbox");
  expect(checks[0]).toBeChecked();
  expect(checks[1]).not.toBeChecked();
  checks.forEach((check) => expect(check).toBeDisabled());
});

it("renders inline and fenced code literally without executing HTML", () => {
  const { container } = render(<AnswerView view={answer("Use `get_tasks`\n\n```html\n<img src=x onerror=alert(1)>\n```")} />);
  expect(screen.getByText("get_tasks").tagName).toBe("CODE");
  expect(container.querySelector("pre code")).toHaveTextContent("<img src=x onerror=alert(1)>");
  expect(container.querySelector("img")).toBeNull();
});

it("re-renders an incomplete streamed Markdown answer as more text arrives", () => {
  const { rerender } = render(<AnswerView view={answer("## Progress\n\n**Still")} />);
  expect(screen.getByRole("heading", { name: "Progress" })).toBeVisible();
  rerender(<AnswerView view={answer("## Progress\n\n**Still running**\n\nComplete [1].")} />);
  expect(screen.getByText("Still running").tagName).toBe("STRONG");
  expect(screen.getByText("Complete [1].")).toBeVisible();
});

it("blocks raw HTML and unsafe Markdown links while keeping safe links", () => {
  // Model-generated content must not introduce executable HTML or URL protocols.
  const text = '<script>alert(1)</script>\n\n<img src="https://example.invalid/pixel">\n\n[Unsafe](javascript:alert%281%29) [Data](data:text/html,test) [Safe](https://example.invalid/docs)';
  const { container } = render(<AnswerView view={answer(text)} />);
  expect(container.querySelector("script, img, iframe")).toBeNull();
  expect(screen.queryByRole("link", { name: "Unsafe" })).not.toBeInTheDocument();
  expect(screen.queryByRole("link", { name: "Data" })).not.toBeInTheDocument();
  expect(screen.getByRole("link", { name: "Safe" })).toHaveAttribute("href", "https://example.invalid/docs");
});

it("shows Markdown image descriptions without loading remote images", () => {
  const { container } = render(<AnswerView view={answer("![Project diagram](https://example.invalid/tracker.png)")} />);
  expect(container.querySelector("img")).toBeNull();
  expect(screen.getByText("Project diagram")).toBeVisible();
});

it("preserves citation types, navigation, snippets and notices", () => {
  render(<MemoryRouter><AnswerView view={answer("**Available result** [1].", {
    citations: [{ id: "source-1", kind: "TASK", refId: "task-1", title: "Review API",
      link: "/projects/project-1/overview?issue=task-1", snippet: "Supporting evidence" }],
    notices: [{ kind: "SCOPE_LIMITED", message: "Some information is unavailable." }],
  })} /></MemoryRouter>);
  expect(screen.getByRole("link", { name: "Review API" })).toHaveAttribute("href", "/projects/project-1/overview?issue=task-1");
  expect(screen.getByText(/Task$/, { selector: "span" })).toBeVisible();
  expect(screen.getByText("Supporting evidence")).toBeVisible();
  expect(screen.getByRole("note")).toHaveTextContent("Some information is unavailable.");
});

it("keeps the Planning summary heading and plain-text answers", () => {
  render(<AnswerView view={answer("Plain answer.", {
    agents: { run: { agentRunId: "run", agentId: "planning", title: "Planning", renderer: "generic", status: "SUCCEEDED" } },
  })} />);
  expect(screen.getByRole("heading", { name: "Summary" })).toBeVisible();
  expect(screen.getByText("Plain answer.")).toBeVisible();
});

it("does not create an empty answer section", () => {
  render(<AnswerView view={initialRequestView} />);
  expect(screen.queryByRole("region", { name: "AI answer" })).not.toBeInTheDocument();
});
