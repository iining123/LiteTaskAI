import { render, screen, waitFor, within } from "@testing-library/react";
import { ConfigProvider } from "antd";
import userEvent from "@testing-library/user-event";
import { BrowserRouter, Link, Route, Routes } from "react-router-dom";
import { beforeEach, expect, it, vi } from "vitest";
import AIChatPage from "./AIChatPage";
import { getCurrentIdentity } from "../api/userApi";
import { AiRequestError, createRequest, confirmAction, deleteConversation, listConversations, getConversationMessages } from "../features/agent-system/api";
vi.mock("../features/agent-system/useProjects", () => ({ useProjects: () => ({
  projects: [{ id: "project-a", name: "Project A" }, { id: "project-b", name: "Project B" }],
  loading: false, error: "", retry: vi.fn(),
}) }));
vi.mock("../api/projectApi", () => ({ listProjectMembers: vi.fn().mockResolvedValue({ items: [] }) }));
vi.mock("../api/userApi", () => ({ getCurrentIdentity: vi.fn() }));
vi.mock("../features/agent-system/api", async (original) => ({
  ...await original<typeof import("../features/agent-system/api")>(), createRequest: vi.fn(), confirmAction: vi.fn(), deleteConversation: vi.fn(), listConversations: vi.fn(), getConversationMessages: vi.fn(),
}));
beforeEach(() => {
  window.history.replaceState({}, "", "/ai-assistant");
  localStorage.clear();
  vi.mocked(getCurrentIdentity).mockResolvedValue({ userId: "user-a", displayName: "Demo User", email: "demo@example.test" });
  vi.mocked(listConversations).mockResolvedValue([]);
  vi.mocked(getConversationMessages).mockReset().mockResolvedValue([]);
  vi.mocked(createRequest).mockReset();
  vi.mocked(confirmAction).mockReset();
  vi.mocked(deleteConversation).mockReset();
  vi.mocked(createRequest).mockImplementation(async (body, receive) => {
    const base = { requestId: body.clientRequestId, schemaVersion: 1 };
    let seq = 0;
    const tokens = { inputCacheHit: 0, inputCacheMiss: 0, output: 0, reasoning: 0 };
    receive({ seq: ++seq, event: { event: "meta", data: { ...base, conversationId: "conversation-" + body.projectId, projectId: body.projectId, mode: "auto" } } });
    for (const agentId of ["risk", "progress"]) {
      receive({ seq: ++seq, event: { event: "agent.started", data: { ...base, agentRunId: agentId, agentId, title: agentId, renderer: "generic" } } });
      receive({ seq: ++seq, event: { event: "agent.completed", data: { ...base, agentRunId: agentId, status: "SUCCEEDED", latencyMs: 100, tokens } } });
    }
    receive({ seq: ++seq, event: { event: "answer", data: { ...base, delta: "Answer for " + body.projectId } } });
    receive({ seq: ++seq, event: { event: "action_proposal", data: { ...base, actionId: body.clientRequestId, toolId: "create_task", summary: "Create task " + body.message, args: { title: body.message }, editableFields: [], expiresAt: "2099-01-01T00:00:00Z" } } });
    receive({ seq: seq + 1, event: { event: "done", data: { ...base, status: "SUCCEEDED", tokens } } });
  });
});
async function selectProject(user: ReturnType<typeof userEvent.setup>, name: string) {
  const select = screen.getByRole("combobox", { name: "Project" });
  await user.click(select);
  await user.click(await screen.findByTitle(name));
}
// Keep modal lifecycle tests independent of browser-only transition timing.
function mountChat() {
  return render(<ConfigProvider theme={{ token: { motion: false } }}><AIChatPage /></ConfigProvider>);
}
it("shows the project-first prompt until a project is selected", async () => {
  const user = userEvent.setup();
  mountChat();
  // Clarify the disabled composer without sending a request or adding a duplicate alert.
  expect(screen.getByRole("heading", { name: "Please select a project first." })).toBeInTheDocument();
  expect(screen.getByRole("textbox", { name: "Message" })).toBeDisabled();
  expect(screen.getByRole("button", { name: /Send/ })).toBeDisabled();
  await selectProject(user, "Project A");
  expect(screen.queryByRole("heading", { name: "Please select a project first." })).not.toBeInTheDocument();
  expect(screen.getByRole("heading", { name: "What can I do for you?" })).toBeInTheDocument();
  expect(screen.getByRole("textbox", { name: "Message" })).toBeEnabled();
  expect(createRequest).not.toHaveBeenCalled();
});
it("requires a project, renders multiple Agents, and clears conversation on project change", async () => {
  const user = userEvent.setup();
  mountChat();
  expect(screen.getByRole("textbox", { name: "Message" })).toBeDisabled();
  await selectProject(user, "Project A");
  await user.type(screen.getByRole("textbox", { name: "Message" }), "First");
  await user.click(screen.getByRole("button", { name: /Send/ }));
  expect(await screen.findByText("Answer for project-a")).toBeInTheDocument();
  expect(screen.getByText("risk")).toBeInTheDocument();
  expect(screen.getByText("progress")).toBeInTheDocument();
  expect(vi.mocked(createRequest).mock.calls[0][0].agentId).toBeUndefined();
  await user.type(screen.getByRole("textbox", { name: "Message" }), "Second");
  await user.click(screen.getByRole("button", { name: /Send/ }));
  await waitFor(() => expect(createRequest).toHaveBeenCalledTimes(2));
  expect(vi.mocked(createRequest).mock.calls[1][0].conversationId).toBe("conversation-project-a");
  await selectProject(user, "Project B");
  expect(screen.queryByText("First")).not.toBeInTheDocument();
  await user.type(screen.getByRole("textbox", { name: "Message" }), "Third");
  await user.click(screen.getByRole("button", { name: /Send/ }));
  await waitFor(() => expect(createRequest).toHaveBeenCalledTimes(3));
  expect(vi.mocked(createRequest).mock.calls[2][0]).toMatchObject({ projectId: "project-b" });
  expect(vi.mocked(createRequest).mock.calls[2][0].conversationId).toBeUndefined();
});
it("keeps an executed card disabled when its turn moves into chat history", async () => {
  const user = userEvent.setup();
  vi.mocked(confirmAction).mockResolvedValue({ actionId: "action", toolId: "create_task", summary: "Created", status: "EXECUTED" });
  mountChat();
  await selectProject(user, "Project A");
  await user.type(screen.getByRole("textbox", { name: "Message" }), "First");
  await user.click(screen.getByRole("button", { name: /Send/ }));
  await user.click(await screen.findByRole("button", { name: "Suggestion 1: First" }));
  await user.click(await screen.findByRole("button", { name: "Execute" }));
  await waitFor(() => expect(screen.queryByRole("dialog", { name: "Suggestion 1" })).not.toBeInTheDocument());
  expect(screen.getByRole("button", { name: "Suggestion 1: First" })).toHaveTextContent("Executed");
  await user.type(screen.getByRole("textbox", { name: "Message" }), "Second");
  await user.click(screen.getByRole("button", { name: /Send/ }));
  await waitFor(() => expect(createRequest).toHaveBeenCalledTimes(2));
  const history = screen.getByRole("button", { name: "Suggestion 1: First" });
  expect(history).toHaveTextContent("Executed");
  await user.click(history);
  const processedReview = await screen.findByRole("dialog", { name: "Suggestion 1" });
  expect(within(processedReview).queryByRole("button", { name: "Execute" })).not.toBeInTheDocument();
  expect(within(processedReview).getByText("Executed", { exact: true })).toBeInTheDocument();
  expect(confirmAction).toHaveBeenCalledOnce();
  await user.click(within(processedReview).getByRole("button", { name: "Close" }));
  await waitFor(() => expect(screen.queryByRole("dialog", { name: "Suggestion 1" })).not.toBeInTheDocument());
  await user.click(screen.getByRole("button", { name: "Suggestion 1: Second" }));
  expect(await screen.findByRole("button", { name: "Execute" })).toBeEnabled();
});
it("retains suggested questions and displays the signed-in user", async () => {
  const user = userEvent.setup();
  mountChat();
  await selectProject(user, "Project A");
  await user.click(screen.getByRole("button", { name: /Summarize today's progress for this project/ }));
  expect(screen.getByRole("textbox", { name: "Message" })).toHaveValue("Summarize today's progress for this project");
  await user.click(screen.getByRole("button", { name: /Send/ }));
  expect(await screen.findByText("Demo User")).toBeInTheDocument();
});

it("restores saved messages after refresh and continues with the same conversation", async () => {
  window.history.replaceState({}, "", "/ai-assistant?project=project-a&conversation=saved-conversation");
  // An explicit conversation link takes precedence over the remembered conversation.
  localStorage.setItem("litetask.ai.recentChat:user-a", "project=project-b&conversation=other-conversation");
  vi.mocked(getConversationMessages).mockResolvedValue([
    { messageId: "m1", role: "USER", content: "Remember November 21" },
    { messageId: "m2", role: "ASSISTANT", content: "Six people, November 21" },
  ]);
  const user = userEvent.setup();
  mountChat();
  expect(await screen.findByText("Remember November 21")).toBeInTheDocument();
  expect(getConversationMessages).toHaveBeenCalledExactlyOnceWith("saved-conversation");
  expect(screen.getByText("Six people, November 21")).toBeInTheDocument();
  await user.type(screen.getByRole("textbox", { name: "Message" }), "When is it?");
  await user.click(screen.getByRole("button", { name: /Send/ }));
  await waitFor(() => expect(createRequest).toHaveBeenCalledOnce());
  expect(vi.mocked(createRequest).mock.calls[0][0].conversationId).toBe("saved-conversation");
  await user.click(screen.getByTitle("Start a new chat"));
  expect(location.search).not.toContain("conversation=");
});

it("reopens the latest chat through the existing AI Assistant link and clears it for a new chat", async () => {
  const user = userEvent.setup();
  vi.mocked(getConversationMessages).mockResolvedValue([
    { messageId: "m1", role: "USER", content: "Saved question" },
    { messageId: "m2", role: "ASSISTANT", content: "Saved answer" },
  ]);
  // Cross a route boundary so the AI Assistant unmounts as it does when opening a task.
  render(<ConfigProvider theme={{ token: { motion: false } }}><BrowserRouter>
    <nav><Link to="/board">Board</Link><Link to="/ai-assistant">AI Assistant</Link></nav>
    <Routes><Route path="/ai-assistant" element={<AIChatPage />} />
      <Route path="/board" element={<h1>Project board</h1>} /></Routes>
  </BrowserRouter></ConfigProvider>);
  await selectProject(user, "Project A");
  await user.type(screen.getByRole("textbox", { name: "Message" }), "Saved question");
  await user.click(screen.getByRole("button", { name: /Send/ }));
  expect(await screen.findByText("Answer for project-a")).toBeInTheDocument();

  await user.click(screen.getByRole("link", { name: "Board" }));
  expect(screen.getByRole("heading", { name: "Project board" })).toBeInTheDocument();
  await user.click(screen.getByRole("link", { name: "AI Assistant" }));
  expect(await screen.findByText("Saved answer")).toBeInTheDocument();
  expect(getConversationMessages).toHaveBeenCalledExactlyOnceWith("conversation-project-a");
  expect(location.search).toBe("?project=project-a&conversation=conversation-project-a");

  await user.click(screen.getByTitle("Start a new chat"));
  await user.click(screen.getByRole("link", { name: "Board" }));
  await user.click(screen.getByRole("link", { name: "AI Assistant" }));
  expect(await screen.findByRole("heading", { name: "Please select a project first." })).toBeInTheDocument();
  expect(getConversationMessages).toHaveBeenCalledTimes(1);
});

it("scrolls after restoring history without scrolling during new turns", async () => {
  window.history.replaceState({}, "", "/ai-assistant?project=project-a&conversation=saved");
  vi.mocked(getConversationMessages).mockResolvedValue([
    { messageId: "m1", role: "USER", content: "Saved question" },
    { messageId: "m2", role: "ASSISTANT", content: "Latest saved answer" },
  ]);
  const descriptor = Object.getOwnPropertyDescriptor(HTMLElement.prototype, "scrollIntoView");
  const scroll = vi.fn(function (this: HTMLElement) {
    return this.previousElementSibling;
  });
  // jsdom has no layout. Check the browser scroll request and where it lands.
  Object.defineProperty(HTMLElement.prototype, "scrollIntoView", { configurable: true, value: scroll });
  try {
    const user = userEvent.setup();
    mountChat();
    expect(scroll).not.toHaveBeenCalled();
    expect(await screen.findByText("Latest saved answer")).toBeInTheDocument();
    // React can render the saved answer before running the effect that scrolls to it.
    await waitFor(() => expect(scroll).toHaveBeenCalledExactlyOnceWith({ block: "nearest" }));
    expect(scroll.mock.results[0]?.value).toContainElement(screen.getByRole("textbox", { name: "Message" }));

    // Distinguish submitting a question from receiving answer events on the stream.
    vi.mocked(createRequest).mockResolvedValueOnce(undefined);
    const input = screen.getByRole("textbox", { name: "Message" });
    const send = screen.getByRole("button", { name: /Send/ });
    await user.type(input, "First follow-up");
    await user.click(send);
    expect(await screen.findByText("First follow-up")).toBeInTheDocument();
    expect(scroll).toHaveBeenCalledTimes(1);

    await user.type(input, "Second follow-up");
    await user.click(send);
    expect(await screen.findByText("Answer for project-a")).toBeInTheDocument();
    expect(scroll).toHaveBeenCalledTimes(1);
  } finally {
    if (descriptor) Object.defineProperty(HTMLElement.prototype, "scrollIntoView", descriptor);
    else Reflect.deleteProperty(HTMLElement.prototype, "scrollIntoView");
  }
});

it("only resumes the signed-in account's remembered conversation", async () => {
  localStorage.setItem("litetask.ai.recentChat:user-a", "project=project-a&conversation=first-account");
  localStorage.setItem("litetask.ai.recentChat:user-b", "project=project-b&conversation=second-account");
  vi.mocked(getCurrentIdentity).mockResolvedValue({ userId: "user-b", email: "second@example.test" });
  vi.mocked(getConversationMessages).mockResolvedValue([
    { messageId: "m1", role: "USER", content: "Other account's own question" },
  ]);
  mountChat();
  expect(await screen.findByText("Other account's own question")).toBeInTheDocument();
  expect(getConversationMessages).toHaveBeenCalledExactlyOnceWith("second-account");
});

it("forgets an automatically reopened conversation that no longer exists", async () => {
  const storageKey = "litetask.ai.recentChat:user-a";
  localStorage.setItem(storageKey, "project=project-a&conversation=deleted-conversation");
  vi.mocked(getConversationMessages).mockRejectedValue(new AiRequestError("Conversation not found", 40401));
  mountChat();
  await waitFor(() => expect(localStorage.getItem(storageKey)).toBeNull());
  expect(getConversationMessages).toHaveBeenCalledExactlyOnceWith("deleted-conversation");
  expect(location.search).toBe("?project=project-a");
  expect(screen.getByRole("textbox", { name: "Message" })).toBeEnabled();
});

it("restores an executed task card and its link without offering Execute again", async () => {
  window.history.replaceState({}, "", "/ai-assistant?project=project-a&conversation=saved");
  vi.mocked(getConversationMessages).mockResolvedValue([
    { messageId: "u", role: "USER", content: "Create saved task", requestId: "r", execution: {
      requestId: "r", status: "SUCCEEDED", citations: [],
      agents: [{ agentRunId: "run", agentId: "planning", title: "Planning", renderer: "generic", status: "SUCCEEDED" }],
      actions: [{ actionId: "saved-action", toolId: "create_task", summary: "Create task", args: { title: "Original" },
        editableFields: ["title"], expiresAt: "2099-01-01T00:00:00Z", status: "EXECUTED", result: { id: "task-id", title: "Edited title" } }],
    } }, { messageId: "a", role: "ASSISTANT", content: "Review the card", requestId: "r" },
  ]);
  const user = userEvent.setup(); mountChat();
  const row = await screen.findByRole("button", { name: "Suggestion 1: Edited title" });
  expect(row).toHaveTextContent("Executed");
  expect(screen.getByRole("link", { name: "Open created task" })).toHaveAttribute("href", "/projects/project-a/board?issue=task-id");
  await user.click(row);
  expect(screen.queryByRole("button", { name: "Execute" })).not.toBeInTheDocument();
  expect(confirmAction).not.toHaveBeenCalled();
});

it("renders saved task and document citations as numbered links without inline excerpts", async () => {
  window.history.replaceState({}, "", "/ai-assistant?project=project-a&conversation=saved");
  vi.mocked(getConversationMessages).mockResolvedValue([
    { messageId: "u", role: "USER", content: "What is at risk?", requestId: "r", execution: {
      requestId: "r", status: "SUCCEEDED", agents: [], actions: [], citations: [
        { id: "c1", kind: "TASK", refId: "task-a", title: "Overdue task",
          link: "/projects/project-a/board?issue=task-a", snippet: "State: TODO\nPriority: URGENT" },
        { id: "c2", kind: "DOCUMENT", refId: "doc-a", title: "Risk decisions",
          link: "/projects/project-a/documents/doc-a", snippet: "Review overdue tasks and deadlines." },
      ],
    } }, { messageId: "a", role: "ASSISTANT", content: "Review these two sources.", requestId: "r" },
  ]);
  mountChat();
  await screen.findByRole("heading", { name: "Sources" });
  expect(screen.getByRole("link", { name: "Overdue task" })).toHaveAttribute("href", "/projects/project-a/board?issue=task-a");
  expect(screen.getByRole("link", { name: "Risk decisions" })).toHaveAttribute("href", "/projects/project-a/documents/doc-a");
  expect(screen.getByText("[1]", { exact: true })).toBeVisible();
  expect(screen.getByText("[2]", { exact: true })).toBeVisible();
  expect(screen.queryByText(/Priority: URGENT|Review overdue tasks and deadlines/)).not.toBeInTheDocument();
});

it("deletes only after confirmation and clears the current chat", async () => {
  window.history.replaceState({}, "", "/ai-assistant?project=project-a&conversation=saved");
  vi.mocked(deleteConversation).mockResolvedValue(undefined);
  const user = userEvent.setup(); mountChat();
  await waitFor(() => expect(screen.queryByText("Loading conversation…")).not.toBeInTheDocument());
  await user.click(screen.getByRole("button", { name: "Delete chat" }));
  expect(deleteConversation).not.toHaveBeenCalled();
  const dialog = await screen.findByRole("dialog", { name: "Delete this chat?" });
  await user.click(within(dialog).getByRole("button", { name: "Delete chat" }));
  await waitFor(() => expect(deleteConversation).toHaveBeenCalledWith("saved"));
  expect(location.search).not.toContain("conversation=");
  expect(localStorage.getItem("litetask.ai.recentChat:user-a")).toBeNull();
});
