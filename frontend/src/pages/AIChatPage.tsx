import { useEffect, useRef, useState } from "react";
import { Button, ConfigProvider, Select, Modal, theme } from "antd";
import { DeleteOutlined, PlusOutlined, SendOutlined, ReloadOutlined, RobotOutlined, ArrowRightOutlined, ArrowUpOutlined, UserOutlined } from "@ant-design/icons";
import { getCurrentIdentity, type CurrentIdentity } from "../api/userApi";
import { useAiRequest } from "../features/agent-system/useAiRequest";
import { useProjects } from "../features/agent-system/useProjects";
import AiResult from "../features/agent-system/components/AiResult";
import type { ActionView, CreateAiRequestBody } from "../features/agent-system/types";
import type { RequestView } from "../features/agent-system/state";
import { restoreHistory } from "../features/agent-system/history";
import { AiRequestError, listConversations, getConversationMessages, deleteConversation, type ConversationSummary } from "../features/agent-system/api";
import styles from "./AIChatPage.module.css";

type Turn = { id: string; message: string; view: RequestView; fromHistory?: boolean };
type ConversationLocation = { projectId: string; conversationId: string };

function updateChatUrl(project?: string, conversation?: string) {
  const url = new URL(location.href);
  if (project) url.searchParams.set("project", project); else url.searchParams.delete("project");
  if (conversation) url.searchParams.set("conversation", conversation); else url.searchParams.delete("conversation");
  window.history.replaceState(window.history.state, "", url);
}

const recentChatKey = (userId: string) => `litetask.ai.recentChat:${userId}`;
const AI_PRIMARY_COLOR = "#2563eb";

function readRecentChat(userId: string): ConversationLocation | undefined {
  const params = new URLSearchParams(localStorage.getItem(recentChatKey(userId)) ?? "");
  const projectId = params.get("project");
  const conversationId = params.get("conversation");
  return projectId && conversationId ? { projectId, conversationId } : undefined;
}

// Keep the original suggestion workflow within the selected project's scope.
const suggestions = [
  "Summarize today's progress for this project",
  "What tasks are overdue or at risk this week?",
  "Generate a description for a new bug fix task",
  "Suggest next actions for each team member",
];

/** A selected project owns its conversation; only backend events create Agent cards. */
export default function AIChatPage() {
  const catalog = useProjects();
  const [projectId, setProjectId] = useState<string | undefined>(() => new URLSearchParams(location.search).get("project") ?? undefined);
  const [input, setInput] = useState("");
  const [turns, setTurns] = useState<Turn[]>([]);
  const firstRestoredTurn = turns[0]?.fromHistory ? turns[0] : undefined;
  const [question, setQuestion] = useState("");
  const [turnId, setTurnId] = useState("");
  const [conversationId, setConversationId] = useState<string | undefined>(() => new URLSearchParams(location.search).get("conversation") ?? undefined);
  const [restoreId, setRestoreId] = useState<string | undefined>(() => new URLSearchParams(location.search).get("conversation") ?? undefined);
  const [history, setHistory] = useState<ConversationSummary[]>([]);
  const [loadingHistory, setLoadingHistory] = useState(false);
  const [historyError, setHistoryError] = useState("");
  const [deleteOpen, setDeleteOpen] = useState(false);
  const [deleting, setDeleting] = useState(false);
  const [deleteError, setDeleteError] = useState("");
  const [actionOutcomes, setActionOutcomes] = useState<Record<string, ActionView>>({});
  const [identity, setIdentity] = useState<CurrentIdentity>();
  const [recentChat, setRecentChat] = useState<ConversationLocation | null>();
  const resumeOnEntry = useRef(!projectId && !conversationId);
  const resumedConversationId = useRef<string | undefined>(undefined);
  const userId = identity?.userId;
  const userName = identity?.displayName?.trim() || identity?.email || "You";
  const ai = useAiRequest(projectId);
  const bottom = useRef<HTMLDivElement>(null);
  const chatHeader = useRef<HTMLElement>(null);
  const [headerIsAboveViewport, setHeaderIsAboveViewport] = useState(false);
  const sendLock = useRef(false);
  useEffect(() => {
    let active = true;
    void getCurrentIdentity().then((user) => {
      if (active) setIdentity(user);
    }).catch(() => undefined);
    return () => { active = false; };
  }, []);
  useEffect(() => {
    // Restoring history replaces this turn. Appending or streaming live turns leaves it in place.
    if (firstRestoredTurn) bottom.current?.scrollIntoView?.({ block: "nearest" });
  }, [firstRestoredTurn]);

  useEffect(() => {
    const header = chatHeader.current;
    if (!header || typeof IntersectionObserver === "undefined") return;

    // Exclude the sticky application header so the shortcut is available once New chat scrolls out of sight.
    const observer = new IntersectionObserver(([entry]) => {
      setHeaderIsAboveViewport(entry.boundingClientRect.bottom <= (entry.rootBounds?.top ?? 0));
    }, { rootMargin: "-65px 0px 0px" });
    observer.observe(header);
    return () => observer.disconnect();
  }, []);

  useEffect(() => {
    // Only a bare AI Assistant entry resumes the last chat. Explicit links and user choices take precedence.
    if (!resumeOnEntry.current || !userId || catalog.loading || catalog.error) return;
    resumeOnEntry.current = false;
    const saved = readRecentChat(userId);
    if (!saved) return;
    if (!catalog.projects.some(project => project.id === saved.projectId)) {
      setRecentChat(null);
      return;
    }
    resumedConversationId.current = saved.conversationId;
    setProjectId(saved.projectId);
    setConversationId(saved.conversationId);
    setRestoreId(saved.conversationId);
    updateChatUrl(saved.projectId, saved.conversationId);
  }, [userId, catalog.loading, catalog.error, catalog.projects]);
  useEffect(() => {
    if (!userId || recentChat === undefined) return;
    // Store only the user's last project and conversation IDs. Messages still come from the history API.
    const key = recentChatKey(userId);
    if (recentChat) {
      const params = new URLSearchParams({ project: recentChat.projectId, conversation: recentChat.conversationId });
      localStorage.setItem(key, params.toString());
    } else {
      localStorage.removeItem(key);
    }
  }, [userId, recentChat]);

  useEffect(() => {
    if (!projectId || catalog.loading) return;
    let active = true;
    void listConversations(projectId).then((items) => { if (active) setHistory(items); }).catch(() => undefined);
    return () => { active = false; };
  }, [projectId, catalog.loading, conversationId]);
  useEffect(() => {
    if (!restoreId || !projectId || catalog.loading) return;
    let active = true;
    setLoadingHistory(true);
    setHistoryError("");
    void getConversationMessages(restoreId).then((messages) => {
      if (!active) return;
      // Keep the full citation for navigation and previews, while compacting the history list.
      setTurns(restoreHistory(messages, restoreId).map(turn => ({ ...turn, fromHistory: true })));
      setRecentChat({ projectId, conversationId: restoreId });
    }).catch((error: unknown) => {
      if (!active) return;
      if (resumedConversationId.current === restoreId && error instanceof AiRequestError &&
          (error.code === 40301 || error.code === 40401)) {
        // A deleted or inaccessible saved chat should not reopen on later visits.
        resumedConversationId.current = undefined;
        setRecentChat(null);
        setRestoreId(undefined);
        setConversationId(undefined);
        setLoadingHistory(false);
        updateChatUrl(projectId);
        return;
      }
      setHistoryError("Could not restore conversation. Start a new chat or select another conversation.");
    })
      .finally(() => { if (active) setLoadingHistory(false); });
    return () => { active = false; };
  }, [restoreId, projectId, catalog.loading]);
  function clearConversation(nextProject = projectId) {
    if (ai.pending) return;
    resumeOnEntry.current = false;
    resumedConversationId.current = undefined;
    setRecentChat(null);
    setActionOutcomes({});
    setRestoreId(undefined);
    setLoadingHistory(false);
    setHistoryError("");
    updateChatUrl(nextProject);
    ai.reset();
    setProjectId(nextProject);
    setTurns([]);
    setQuestion("");
    setConversationId(undefined);
    setInput("");
  }
  async function removeConversation() {
    if (!conversationId || ai.pending || deleting) return;
    setDeleting(true); setDeleteError("");
    try {
      await deleteConversation(conversationId);
      setHistory(current => current.filter(item => item.conversationId !== conversationId));
      clearConversation(); setDeleteOpen(false);
    } catch (error) { setDeleteError(error instanceof Error ? error.message : "Could not delete conversation."); }
    finally { setDeleting(false); }
  }
  async function send() {
    const text = input.trim();
    if (!projectId || !text || ai.pending || loadingHistory || historyError || sendLock.current) return;
    sendLock.current = true;
    try {
      if (question) setTurns((current) => [...current, { id: turnId, message: question, view: ai.view }]);
      setTurnId(crypto.randomUUID());
      setQuestion(text);
      setInput("");
      const body: Omit<CreateAiRequestBody, "clientRequestId"> = {
        projectId, message: text, conversationId: ai.view.conversationId ?? conversationId,
      };
      const result = await ai.start(body);
      if (result?.conversationId) {
        setConversationId(result.conversationId);
        setRecentChat({ projectId, conversationId: result.conversationId });
        updateChatUrl(projectId, result.conversationId);
      }
    } finally {
      sendLock.current = false;
    }
  }
  async function retry() {
    const result = await ai.retry();
    if (projectId && result?.conversationId) {
      setConversationId(result.conversationId);
      setRecentChat({ projectId, conversationId: result.conversationId });
      updateChatUrl(projectId, result.conversationId);
    }
  }
  const displayedTurns: Turn[] = [...turns, ...(question ? [{ id: turnId, message: question, view: ai.view }] : [])]
    .map(turn => ({ ...turn, view: { ...turn.view, actions: turn.view.actions.map(proposal => ({
      ...proposal, ...actionOutcomes[proposal.actionId],
    })) } }));
  function scrollToPageTop() {
    const reducedMotion = window.matchMedia?.("(prefers-reduced-motion: reduce)").matches;
    chatHeader.current?.focus({ preventScroll: true });
    window.scrollTo({ top: 0, behavior: reducedMotion ? "instant" : "smooth" });
  }

  const initials = userName.split(/\s+/).filter(Boolean).slice(0, 2).map((part) => part[0]?.toUpperCase()).join("");

  // Match Ant Design controls and popups to the page's light palette.
  return <ConfigProvider theme={{ algorithm: theme.defaultAlgorithm, token: { colorPrimary: AI_PRIMARY_COLOR, colorBgContainer: "#ffffff", borderRadius: 8 } }}>
    <div className={styles.aiPage}>
      <div className={styles.inner}>
        <header className={styles.header} ref={chatHeader} tabIndex={-1}>
          <h1><RobotOutlined /> AI Assistant</h1>
          <Button title="Start a new chat" icon={<PlusOutlined />} disabled={ai.pending} onClick={() => clearConversation()}>New chat</Button>
        </header>
        <div className={styles.projectRow}>
          <label htmlFor="ai-chat-project">Project</label>
          <Select id="ai-chat-project" showSearch optionFilterProp="label" placeholder="Select a project"
            value={projectId} loading={catalog.loading} disabled={ai.pending || catalog.loading}
            options={catalog.projects.map((project) => ({ value: project.id, label: project.name }))}
            onChange={(id: string) => clearConversation(id)} />
        </div>
        {projectId && <div className={styles.projectRow}>
          <label htmlFor="ai-chat-history">History</label>
          <Select id="ai-chat-history" placeholder="Select a previous conversation" value={conversationId}
            loading={loadingHistory} disabled={ai.pending} options={history.map((item) => ({ value: item.conversationId, label: item.title }))}
            onChange={(id: string) => { setActionOutcomes({}); ai.reset(); setTurns([]); setQuestion(""); setConversationId(id); setRestoreId(id); updateChatUrl(projectId, id); }} />
          <Button aria-label="Delete chat" danger icon={<DeleteOutlined />} disabled={!conversationId || ai.pending || loadingHistory || deleting}
            onClick={() => { setDeleteError(""); setDeleteOpen(true); }}>Delete chat</Button>
        </div>}
        <Modal title="Delete this chat?" open={deleteOpen} okText="Delete chat" okButtonProps={{ danger: true }}
          confirmLoading={deleting} onOk={() => void removeConversation()}
          onCancel={() => { if (!deleting) setDeleteOpen(false); }} closable={!deleting}
          cancelButtonProps={{ disabled: deleting }} mask={{ closable: !deleting }} keyboard={!deleting}>
          <p>This chat will be removed from your history. Project tasks, documents and usage records will remain.</p>
          {deleteError && <p role="alert">{deleteError}</p>}
        </Modal>
        {loadingHistory && <p role="status">Loading conversation…</p>}
        {historyError && <p role="alert">{historyError}</p>}
        {catalog.error && <div role="alert" className={styles.error}>{catalog.error}
          <Button icon={<ReloadOutlined />} onClick={catalog.retry}>Retry</Button></div>}
        {!catalog.loading && !catalog.error && !catalog.projects.length && <p role="status">No projects available.</p>}
        <section className={styles.messages} aria-label="Conversation">
          {displayedTurns.map((turn) => <article key={turn.id} className={styles.turn}>
            <div className={styles.question}>
              <div className={styles.questionHeader}><span className={styles.avatar} aria-hidden="true">{initials || <UserOutlined />}</span><strong>{userName}</strong></div>
              <p>{turn.message}</p>
            </div>
            {/* Reuse numbered proposals; editing and decisions happen in the review modal. */}
            <AiResult view={turn.view} pending={turn.id === turnId && ai.pending} projectId={projectId} actionPresentation="list"
              hideSourceSnippets={turn.fromHistory}
              onActionProcessed={action => setActionOutcomes(current => ({ ...current, [action.actionId]: action }))}
              onRetry={turn.id === turnId && ai.canRetry ? () => void retry() : undefined} />
          </article>)}
          {!displayedTurns.length && !loadingHistory && <div className={styles.empty}>
            {/* Make the project prerequisite explicit while the composer is disabled. */}
            <RobotOutlined /><h2>{projectId ? "What can I do for you?" : "Please select a project first."}</h2>
            <section className={styles.suggestions} aria-label="Suggestions">
              {suggestions.map((suggestion) => <button type="button" key={suggestion} disabled={!projectId || ai.pending}
                onClick={() => setInput(suggestion)}><ArrowRightOutlined /><span>{suggestion}</span></button>)}
            </section>
          </div>}
        </section>
        <form className={styles.composer} onSubmit={(event) => { event.preventDefault(); void send(); }}>
          {displayedTurns.length > 0 && headerIsAboveViewport && (
            <Button className={styles.backToTop} htmlType="button" icon={<ArrowUpOutlined />}
              aria-label="Back to top" title="Back to top" onClick={scrollToPageTop}>
              <span className={styles.backToTopLabel}>Back to top</span>
            </Button>
          )}
          <label className={styles.inputLabel} htmlFor="ai-chat-input">Message</label>
          <textarea id="ai-chat-input" value={input} onChange={(event) => setInput(event.target.value)}
            placeholder="Message LiteTask AI…" maxLength={4000} disabled={!projectId || ai.pending || loadingHistory || Boolean(historyError)}
            onKeyDown={(event) => {
              if (event.key === "Enter" && !event.shiftKey && !event.nativeEvent.isComposing) { event.preventDefault(); void send(); }
            }} />
          <div className={styles.composerFooter}>
            <span>{input.length} / 4000</span>
            <ConfigProvider wave={{ disabled: true }} theme={{ components: { Button: {
              colorPrimaryHover: AI_PRIMARY_COLOR,
              colorPrimaryActive: AI_PRIMARY_COLOR,
            } } }}>
              <Button title="Send message" htmlType="submit" type="primary" icon={<SendOutlined />} loading={ai.pending}
                disabled={!projectId || !input.trim() || ai.pending || loadingHistory || Boolean(historyError)}>Send</Button>
            </ConfigProvider>
          </div>
        </form>
        <div ref={bottom} aria-hidden="true" />
      </div>
    </div>
  </ConfigProvider>;
}
