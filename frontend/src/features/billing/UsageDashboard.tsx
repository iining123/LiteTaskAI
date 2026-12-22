import { useCallback, useEffect, useMemo, useState } from "react";
import { Button, ConfigProvider, DatePicker, Modal, Segmented, Spin, theme } from "antd";
import enUS from "antd/locale/en_US";
import { CalendarOutlined, GlobalOutlined, ReloadOutlined, EditOutlined, SearchOutlined, ClockCircleOutlined } from "@ant-design/icons";
import dayjs from "dayjs";
import { billingClient } from "./api";
import type { BillingClient, BillingOverview, UsageQuery, UsageRequest } from "./types";
import { daysToReset, mergeMembers, number, recentRange, requestLabels, todayIn, tokenTotal, validCap, validRange, zoned } from "./model";
import ErrorNotice from "./ErrorNotice";
import { useResource } from "./useResource";
import styles from "../../pages/AIUsagePage.module.css";

const sourceText = (source: string | null) => source === "MEMBER" ? "Individual" : source === "DEFAULT" ? "Workspace default" : "No limit";
const statusText: Record<string, string> = { SUCCEEDED: "Completed", PARTIAL: "Partially completed", FAILED: "Failed", CANCELLED: "Cancelled" };
// Nullable metadata in shared history samples must not imply a successful or failed request.
const historyStatus = (status: UsageRequest["status"]) => status === null ? "Unavailable" : statusText[status];
const historyPreview = (preview: UsageRequest["messagePreview"]) => preview ?? "Preview unavailable";
// Match the reviewed compact request table; the contract permits explicit sizes up to 100.
const PAGE_SIZE = 5;
function Loading() { return <div className={styles.empty} role="status"><Spin size="small" /> Loading usage...</div>; }

/** Live uses gateway APIs. The explicit development route injects a separate in-memory client. */
export default function UsageDashboard({ client = billingClient }: { client?: BillingClient }) {
  const [revision, retry] = useState(0);
  const workspaces = useResource(useCallback(() => client.workspaces(), [client]), revision);
  const [selection, select] = useState("");
  const workspace = workspaces.data?.find(item => item.id === selection) ?? workspaces.data?.[0];
  return <ConfigProvider locale={enUS} theme={{ algorithm: theme.defaultAlgorithm, token: { colorPrimary: "#275fba", colorBgContainer: "#fff", borderRadius: 6 } }}>
    <div className={styles.page}><div className={styles.inner}>
      <div className={styles.workspacePicker}><label>Workspace <select aria-label="Workspace" value={workspace?.id ?? ""} disabled={!workspaces.data?.length}
        onChange={event => select(event.target.value)}>{workspaces.data?.map(item => <option key={item.id} value={item.id}>{item.name}</option>)}</select></label></div>
      {workspaces.error ? <ErrorNotice error={workspaces.error} retry={() => retry(v => v + 1)} /> : workspaces.loading ? <Loading />
        : workspace ? <WorkspaceUsage key={workspace.id} client={client} workspaceId={workspace.id} workspaceName={workspace.name}
          isOwner={(workspace.currentUserRole ?? workspace.role) === "OWNER"} />
          : <><h1>AI Usage</h1><p>No workspaces available.</p></>}
    </div></div>
  </ConfigProvider>;
}

function WorkspaceUsage({ client, workspaceId, workspaceName, isOwner }: { client: BillingClient; workspaceId: string; workspaceName: string; isOwner: boolean }) {
  const [revision, refresh] = useState(0);
  const [overviewRevision, refreshOverview] = useState(0);
  const overview = useResource(useCallback(() => client.overview(workspaceId), [client, workspaceId]), overviewRevision + revision);
  const access = useResource(useCallback(() => client.adminAccess(workspaceId), [client, workspaceId]), revision);
  const updated = overview.updatedAt;
  useEffect(() => {
    // Poll only overview, and only while visible. Reset boundaries remain owned by billing.
    const refreshVisible = () => { if (document.visibilityState === "visible") refreshOverview(v => v + 1); };
    const timer = window.setInterval(refreshVisible, 30000);
    document.addEventListener("visibilitychange", refreshVisible);
    return () => { clearInterval(timer); document.removeEventListener("visibilitychange", refreshVisible); };
  }, []);
  const tz = overview.data?.period.timezone;
  return <>
    <header className={styles.heading}><div><h1>AI Usage</h1><p className={styles.muted}>{workspaceName}
      {overview.data && ` / ${zoned(overview.data.period.start, tz!)} – ${dayjs(zoned(overview.data.period.nextResetAt, tz!, "YYYY-MM-DD")).subtract(1, "day").format("D MMM YYYY")}`}</p></div>
      <div className={styles.headingActions}>{updated && tz && <small>Updated {zoned(updated, tz, "HH:mm")}</small>}
        <Button aria-label="Refresh usage" title="Refresh usage" icon={<ReloadOutlined />} loading={overview.loading} onClick={() => refresh(v => v + 1)} /></div></header>
    {Boolean(overview.error) && <ErrorNotice error={overview.error} retry={() => refreshOverview(v => v + 1)} />}
    {!overview.data ? !overview.error && <Loading /> : <>
      <Overview data={overview.data} />
      <PersonalUsage key={tz} client={client} workspaceId={workspaceId} tz={tz!} revision={revision} />
      {access.error ? <ErrorNotice error={access.error} retry={() => refresh(v => v + 1)} />
        : access.data && <AdminUsage client={client} workspaceId={workspaceId} overview={overview.data} revision={revision} isOwner={isOwner}
          onSaved={() => refresh(v => v + 1)} />}
      <footer className={styles.footer}><span><GlobalOutlined /> All dates and times: {tz}</span><span><ClockCircleOutlined /> Balance refreshes every 30 seconds while visible</span></footer>
    </>}
  </>;
}

function Overview({ data }: { data: BillingOverview }) {
  const { workspace: quota, me, period } = data;
  const width = (amount: number) => `${Math.max(0, Math.min(100, amount / Math.max(1, quota.limit, quota.used + quota.held) * 100))}%`;
  return <>
    {quota.available < 0 && <div className={styles.banner} role="status"><strong>Your workspace is over quota</strong>
      <p>New AI requests are paused. Your quota resets on {zoned(period.nextResetAt, period.timezone, "D MMM YYYY [at] HH:mm")} ({period.timezone}).</p></div>}
    <section className={styles.overview} aria-label="Billing overview">
      <article aria-label="Workspace quota"><div className={styles.metricLabel}>Workspace quota <span className={styles.badge}>{data.planName}</span></div>
        <strong className={`${styles.bigNumber} ${quota.available < 0 ? styles.danger : ""}`}>{number(quota.available)}</strong><p>tokens available {quota.available < 0 && <b className={styles.danger}> / Over quota</b>}</p>
        <small>{number(quota.limit)} tokens per billing period</small>
        <div className={styles.quotaBar} role="img" aria-label={`${number(quota.used)} used, ${number(quota.held)} held, ${number(quota.available)} available`}>
          <span style={{ width: width(quota.used), background: "#248b75" }} /><span style={{ width: width(quota.held), background: "#d7ac68" }} /></div>
        <div className={styles.legend}><span>● Used {number(quota.used)}</span><span>● Held {number(quota.held)}</span><span>● Available</span></div></article>
      <article aria-label="Next reset"><div className={styles.metricLabel}><CalendarOutlined /> Next reset</div>
        <strong className={styles.resetDate}>{zoned(period.nextResetAt, period.timezone)}</strong>
        <p>{zoned(period.nextResetAt, period.timezone, "HH:mm")} / in {daysToReset(period.nextResetAt, period.timezone)} days</p><small><GlobalOutlined /> {period.timezone}</small></article>
      <article aria-label="My usage"><div className={styles.metricLabel}>My usage <small>/ this period</small></div><strong className={styles.bigNumber}>{number(me.used)}</strong><p>tokens</p>
        <small>{me.cap === null ? "No individual limit" : `${number(me.available ?? 0)} remaining of ${number(me.cap)}`}</small><p className={styles.muted}>{sourceText(me.capSource)}</p></article>
    </section>
  </>;
}

function PersonalUsage({ client, workspaceId, tz, revision }: { client: BillingClient; workspaceId: string; tz: string; revision: number }) {
  const [period, setPeriod] = useState("7");
  const [range, setRange] = useState(() => recentRange(7, tz));
  const [draft, setDraft] = useState(range);
  const [projectId, setProject] = useState("");
  const [metric, setMetric] = useState<"requests" | "tokens">("requests");
  const [page, setPage] = useState(1);
  const [query, setQuery] = useState("");
  const [result, setResult] = useState("");
  const [request, setRequest] = useState<UsageRequest>();
  const [retry, setRetry] = useState(0);
  const projects = useResource(useCallback(() => client.projects(workspaceId), [client, workspaceId]), revision + retry);
  const filters = useMemo<UsageQuery>(() => ({ ...range, workspaceId, tz, scope: "me", ...(projectId ? { projectId } : {}) }), [range, workspaceId, tz, projectId]);
  const activity = useResource(useCallback(async () => {
    const [summary, series] = await Promise.all([client.summary(filters), client.timeseries(filters)]);
    return { summary, series };
  }, [client, filters]), revision + retry);
  const history = useResource(useCallback(() => client.requests(filters, page, PAGE_SIZE), [client, filters, page]), revision + retry);
  const points = activity.data?.series.points ?? [];
  const values = points.map(point => metric === "requests" ? point.requests : tokenTotal(point.tokens));
  const max = Math.max(1, ...values);
  const today = dayjs(todayIn(tz));
  return <>
    <section className={styles.section} aria-label="My activity"><div className={styles.sectionHeader}><h2>My activity</h2><div className={styles.filters}>
      <select aria-label="Date range" value={period} onChange={event => {
        setPeriod(event.target.value); setDraft(range);
        if (event.target.value !== "custom") { const next = recentRange(Number(event.target.value), tz); setRange(next); setDraft(next); setPage(1); }
      }}><option value="7">Last 7 days</option><option value="30">Last 30 days</option><option value="custom">Custom dates</option></select>
      <select aria-label="Project" value={projectId} disabled={projects.loading || Boolean(projects.error)} onChange={event => { setProject(event.target.value); setPage(1); }}>
        <option value="">All projects</option>{projects.data?.map(item => <option key={item.id} value={item.id}>{item.name}</option>)}</select>
      <Segmented aria-label="Trend metric" value={metric} onChange={setMetric} options={[{ label: "Requests", value: "requests" }, { label: "Tokens", value: "tokens" }]} /></div></div>
      {Boolean(projects.error) && <ErrorNotice error={projects.error} retry={() => setRetry(v => v + 1)} />}
      {period === "custom" && <form className={styles.dates} onSubmit={event => { event.preventDefault(); if (validRange(draft.start, draft.end, todayIn(tz))) { setRange(draft); setPage(1); } }}>
        {/* Calendar-day values are inclusive and use English labels, independently of system locale. */}
        <label>Start date<DatePicker aria-label="Start date" classNames={{ popup: { root: "p6-calendar" } }} inputReadOnly allowClear={false} format="DD MMM YYYY" value={dayjs(draft.start).locale("en")}
          maxDate={dayjs(draft.end)} onChange={date => { if (date) setDraft(current => ({ ...current, start: date.format("YYYY-MM-DD") })); }} /></label>
        <label>End date<DatePicker aria-label="End date" classNames={{ popup: { root: "p6-calendar" } }} inputReadOnly allowClear={false} format="DD MMM YYYY" value={dayjs(draft.end).locale("en")}
          minDate={dayjs(draft.start)} maxDate={today} onChange={date => { if (date) setDraft(current => ({ ...current, end: date.format("YYYY-MM-DD") })); }} /></label>
        <Button htmlType="submit" disabled={!validRange(draft.start, draft.end, todayIn(tz))}>Apply</Button></form>}
      <p className={styles.muted}>{dayjs(range.start).locale("en").format("D MMM")} – {dayjs(range.end).locale("en").format("D MMM YYYY")} / {tz}</p>
      {activity.error ? <ErrorNotice error={activity.error} retry={() => setRetry(v => v + 1)} /> : activity.loading ? <Loading /> : activity.data && <>
        {!points.length ? <p className={styles.empty}>No activity in this date range.</p> : <figure className={styles.chart} aria-label={`Daily ${metric} chart`}>
          <figcaption className={styles.srOnly}>Your daily {metric}, {range.start} to {range.end}, {tz}</figcaption><div className={styles.bars}>{points.map((point, index) => <div className={styles.barColumn} key={point.day}>
            <span>{values[index] ? number(values[index]) : ""}</span><div className={styles.barTrack} title={`${point.day}: ${number(values[index])} ${metric}`}><div className={styles.bar} style={{ height: `${values[index] / max * 100}%` }} /></div>
            <small>{dayjs(point.day).locale("en").format("DD MMM")}</small></div>)}</div></figure>}
        <p className={styles.activityTotals}><strong>{number(activity.data.summary.requests)}</strong> requests <strong>{number(tokenTotal(activity.data.summary.tokens))}</strong> measured tokens</p>
      </>}
    </section>
    <section className={styles.section} aria-label="My requests"><div className={styles.sectionHeader}><h2>My requests</h2><div className={styles.filters}>
      <label className={styles.search}><SearchOutlined /><input aria-label="Search this page" placeholder="Search this page" value={query} onChange={event => setQuery(event.target.value)} /></label>
      <select aria-label="Filter results on this page" value={result} onChange={event => setResult(event.target.value)}><option value="">All results</option>{Object.entries(statusText).map(([value, label]) => <option key={value} value={value}>{label}</option>)}</select></div></div>
      {(query || result) && <p className={styles.muted}>Filters apply to this page of results.</p>}
      {history.error ? <ErrorNotice error={history.error} retry={() => setRetry(v => v + 1)} /> : history.loading ? <Loading /> : history.data && <>
        <div className={styles.tableWrap}><table><thead><tr><th>Started ({tz})</th><th>Request</th><th>Mode</th><th>Tokens</th><th>Result</th></tr></thead><tbody>
          {history.data.items.filter(item => (!result || item.status === result) && (item.messagePreview ?? "").toLowerCase().includes(query.toLowerCase())).map(item => <tr key={item.requestId}>
            <td className={styles.nowrap}>{zoned(item.startedAt, tz, "D MMM")}<small>{zoned(item.startedAt, tz, "HH:mm")}</small></td>
            <td><button className={styles.textButton} onClick={() => setRequest(item)}>{historyPreview(item.messagePreview)}</button></td><td>{item.mode}</td><td>{number(tokenTotal(item.tokens))}</td>
            <td><span className={item.status === "FAILED" ? styles.danger : ""}>{historyStatus(item.status)}</span>{requestLabels(item).map(label => <small key={label} className={styles.badge}>{label}</small>)}</td></tr>)}
        </tbody></table></div>{!history.data.items.length && <p className={styles.empty}>No requests in this date range.</p>}
        <div className={styles.pagination}><small>{number(history.data.total)} requests</small><div><Button size="small" aria-label="Previous page" disabled={page <= 1} onClick={() => setPage(v => v - 1)}>Previous</Button>
          <span>Page {page} of {Math.max(1, Math.ceil(history.data.total / PAGE_SIZE))}</span><Button size="small" aria-label="Next page" disabled={page * PAGE_SIZE >= history.data.total} onClick={() => setPage(v => v + 1)}>Next</Button></div></div>
      </>}
      <Modal title="Request details" open={Boolean(request)} onCancel={() => setRequest(undefined)} footer={<Button onClick={() => setRequest(undefined)}>Close</Button>}>
        {request && <><p>{historyPreview(request.messagePreview)}</p><p>{zoned(request.startedAt, tz, "D MMM YYYY HH:mm")} ({tz})</p><p>{historyStatus(request.status)} / {number(tokenTotal(request.tokens))} measured tokens</p>
          {requestLabels(request).map(label => <p key={label}>{label}</p>)}<small>Request ID: {request.requestId}</small></>}
      </Modal>
    </section>
  </>;
}

function AdminUsage({ client, workspaceId, overview, revision, isOwner, onSaved }: { client: BillingClient; workspaceId: string; overview: BillingOverview; revision: number; isOwner: boolean; onSaved: () => void }) {
  const [retry, setRetry] = useState(0);
  const [group, setGroup] = useState<"agent" | "model">("agent");
  // Owner roles can occur on multiple rows. Only the signed-in owner's row is editable here.
  const identity = useResource(useCallback(async () => isOwner ? client.currentUserId() : undefined, [client, isOwner]), revision + retry);
  const editableOwnerId = isOwner && !identity.error ? identity.data : undefined;
  const members = useResource(useCallback(async () => {
    const [billing, people] = await Promise.all([client.members(workspaceId), client.people(workspaceId)]);
    return { billing, people };
  }, [client, workspaceId]), revision + retry);
  const rows = members.data ? mergeMembers(members.data.people, members.data.billing.items, overview.defaultMemberCap) : [];
  const tz = overview.period.timezone;
  const periodStart = zoned(overview.period.start, tz, "YYYY-MM-DD");
  const groupQuery = useMemo<UsageQuery>(() => ({ start: periodStart, end: todayIn(tz), workspaceId, tz, scope: "workspace" }), [periodStart, workspaceId, tz]);
  const breakdown = useResource(useCallback(() => client.breakdown(groupQuery, group), [client, groupQuery, group]), revision + retry);
  const [edit, setEdit] = useState<{ userId?: string; name: string; value: string; mode: "limit" | "default" }>();
  const [pending, setPending] = useState(false);
  const [error, setError] = useState<unknown>();
  const [saved, setSaved] = useState("");
  const cap = edit?.mode === "default" ? null : Number(edit?.value);
  const sum = rows.reduce((total, row) => total + (edit?.userId === row.userId ? cap ?? overview.defaultMemberCap ?? 0 : !edit?.userId && row.usage.capSource !== "MEMBER" ? cap ?? 0 : row.usage.cap ?? 0), 0);
  async function save() {
    if (!edit || pending || (edit.mode === "limit" && !validCap(edit.value))) return;
    setPending(true); setError(undefined);
    try {
      if (edit.userId) await client.setCap(workspaceId, edit.userId, cap);
      else await client.setDefault(workspaceId, cap);
      setEdit(undefined); setSaved("Limit updated. Changes apply to the current billing period."); onSaved();
    } catch (failure) { setError(failure); } finally { setPending(false); }
  }
  return <>
    <section className={styles.section} aria-label="Member usage"><div className={styles.sectionHeader}><h2>Member usage</h2><span className={styles.muted}>Admin only / Current billing period</span></div>
      {saved && <p role="status" className={styles.success}>{saved}</p>}
      {Boolean(identity.error) && <ErrorNotice error={identity.error} retry={() => setRetry(v => v + 1)} />}
      {members.error ? <ErrorNotice error={members.error} retry={() => setRetry(v => v + 1)} /> : members.loading ? <Loading /> : <div className={styles.tableWrap}><table>
        <thead><tr><th>Member</th><th>Used tokens</th><th>Limit</th><th>Remaining</th><th><span className={styles.srOnly}>Actions</span></th></tr></thead><tbody>{rows.map(row => <tr key={row.userId}>
          <td><strong>{row.displayName || row.email || row.userId}</strong> <span className={styles.badge}>{row.role}</span><small>{row.email}</small></td><td>{number(row.usage.used)}</td>
          <td>{row.usage.cap === null ? "No limit" : number(row.usage.cap)}<small>{sourceText(row.usage.capSource)}</small></td><td className={(row.usage.available ?? 0) < 0 ? styles.danger : ""}>{row.usage.available === null ? "—" : number(row.usage.available)}</td>
          <td>{row.role === "OWNER" && row.userId !== editableOwnerId ? <small>Owner</small> : <Button size="small" aria-label={`Set limit for ${row.displayName || row.email || row.userId}`} icon={<EditOutlined />} onClick={() => {
            setError(undefined); setEdit({ userId: row.userId, name: row.displayName || row.email || row.userId, value: String(row.usage.cap ?? ""), mode: row.usage.capSource === "MEMBER" ? "limit" : "default" });
          }}>Set limit</Button>}</td></tr>)}</tbody></table>{!rows.length && <p className={styles.empty}>No members available.</p>}</div>}
    </section>
    <section className={styles.section} aria-label="Default member limit"><div className={styles.sectionHeader}><h2>Default member limit</h2></div><div className={styles.defaultRow}>
      <p><strong>{overview.defaultMemberCap === null ? "No limit" : number(overview.defaultMemberCap)}</strong> <span className={styles.muted}>tokens per member, per billing period</span></p><Button aria-label="Edit limit" icon={<EditOutlined />} onClick={() => {
        setError(undefined); setEdit({ name: "Default member limit", value: String(overview.defaultMemberCap ?? ""), mode: overview.defaultMemberCap === null ? "default" : "limit" });
      }}>Edit limit</Button></div></section>
    <section className={styles.section} aria-label="Workspace breakdown"><div className={styles.sectionHeader}><h2>Workspace breakdown</h2><Segmented aria-label="Group usage by" value={group} onChange={setGroup} options={[{ label: "Agent", value: "agent" }, { label: "Model", value: "model" }]} /></div>
      <p className={styles.muted}>Current billing period / {tz}</p>{breakdown.error ? <ErrorNotice error={breakdown.error} retry={() => setRetry(v => v + 1)} /> : breakdown.loading ? <Loading /> : !breakdown.data?.items.length ? <p className={styles.empty}>No usage data.</p>
        : <div className={styles.tableWrap}><table><thead><tr><th>{group === "agent" ? "Agent" : "Model"}</th><th>Requests</th><th>Tokens</th></tr></thead><tbody>{breakdown.data.items.map(item => <tr key={item.key}><td>{item.key}</td><td>{number(item.requests)}</td><td>{number(tokenTotal(item.tokens))}</td></tr>)}</tbody></table></div>}
    </section>
    <Modal title={edit?.userId ? `Set limit for ${edit.name}` : "Default member limit"} open={Boolean(edit)} closable={!pending} mask={{ closable: !pending }} keyboard={!pending}
      onCancel={() => { if (!pending) setEdit(undefined); }} footer={<><Button disabled={pending} onClick={() => setEdit(undefined)}>Cancel</Button><Button type="primary" loading={pending} disabled={!edit || (edit.mode === "limit" && !validCap(edit.value))} onClick={() => void save()}>Save limit</Button></>}>
      {edit && <div className={styles.capForm}><p>Changes apply immediately to the current billing period.</p>
        <label><input type="radio" name="cap-mode" checked={edit.mode === "limit"} onChange={() => setEdit({ ...edit, mode: "limit" })} /> Set a token limit</label>
        <label>Token limit<input aria-label="Token limit" type="text" inputMode="numeric" value={edit.value} disabled={edit.mode !== "limit"} onChange={event => setEdit({ ...edit, value: event.target.value })} /></label>
        <label><input type="radio" name="cap-mode" checked={edit.mode === "default"} onChange={() => setEdit({ ...edit, mode: "default" })} /> {edit.userId ? "Use workspace default" : "No limit"}</label>
        <p className={styles.muted}>{edit.userId ? `Clearing an individual limit restores the workspace default (${overview.defaultMemberCap === null ? "no limit" : `${number(overview.defaultMemberCap)} tokens`}).` : "Members with individual limits keep their overrides."}</p>
        {edit.mode === "limit" && edit.value && !validCap(edit.value) && <p role="alert" className={styles.danger}>Enter a whole number of tokens, zero or greater.</p>}
        {sum > overview.workspace.limit && <div className={styles.warning} role="note">Combined member limits exceed the workspace allowance. The workspace quota remains the final limit.</div>}
        {Boolean(error) && <ErrorNotice error={error} />}</div>}
    </Modal>
  </>;
}
