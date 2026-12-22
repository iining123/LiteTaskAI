#!/usr/bin/env python3
"""P5 local-only demo data and Gateway smoke checks (Python standard library)."""
from __future__ import annotations

import argparse
import json
import os
from pathlib import Path
import socket
import subprocess
import sys
import time
from datetime import date, timedelta
from urllib.error import HTTPError, URLError
from urllib.parse import urlencode, urlparse
from urllib.request import Request, urlopen
from uuid import UUID, uuid4

BACKEND = Path(__file__).resolve().parents[1]
MARKER = "P5_DEMO_A_MANAGED"
WORKSPACE = "P5 Demo A"
PROJECT = "P5 Demo A Risk Workflow"


class DemoError(RuntimeError):
    pass


def unwrap(body):
    if not isinstance(body, dict) or "code" not in body:
        raise DemoError("Expected the Gateway API response envelope")
    if body["code"] != 0:
        raise DemoError(f"API error {body['code']}: {body.get('message', 'unknown')}")
    return body.get("data")


class Client:
    def __init__(self, base_url, token="", timeout=30):
        parsed = urlparse(base_url)
        if parsed.scheme not in ("http", "https") or parsed.hostname not in ("localhost", "127.0.0.1", "::1"):
            raise DemoError("P5 scripts only target a local Gateway (localhost or loopback)")
        if parsed.username or parsed.password or parsed.query or parsed.fragment:
            raise DemoError("Gateway URL must not contain credentials, query or fragment")
        self.base_url = base_url.rstrip("/")
        self.token = token
        self.timeout = timeout

    def open(self, method, path, data=None, content_type="application/json", accept="application/json"):
        headers = {"Accept": accept, "X-Trace-Id": str(uuid4())}
        if self.token:
            headers["Authorization"] = "Bearer " + self.token
        if data is not None:
            headers["Content-Type"] = content_type
        request = Request(self.base_url + path, data=data, headers=headers, method=method)
        try:
            return urlopen(request, timeout=self.timeout)
        except HTTPError as exc:
            # Never print request credentials or response token payloads.
            try:
                message = json.loads(exc.read()).get("message", "request rejected")
            except (ValueError, AttributeError):
                message = "request rejected"
            raise DemoError(f"{method} {path}: HTTP {exc.code}: {message}") from exc
        except (URLError, TimeoutError, socket.timeout) as exc:
            raise DemoError(f"Cannot reach local Gateway at {self.base_url}: {exc}") from exc

    def api(self, method, path, body=None):
        raw = json.dumps(body, ensure_ascii=False).encode() if body is not None else None
        with self.open(method, path, raw) as response:
            return unwrap(json.load(response))

    def items(self, path, query=None, documents=False):
        page = 1
        while True:
            params = dict(query or {})
            params.update({"pageNum" if documents else "page": page,
                           "pageSize" if documents else "size": 100})
            result = self.api("GET", path + "?" + urlencode(params))
            if not isinstance(result, dict) or not isinstance(result.get("items"), list):
                raise DemoError("Expected paginated data.items")
            yield from result["items"]
            if not result.get("hasNext", page < result.get("totalPages", 1)):
                return
            page += 1
            if page > 1000:
                raise DemoError("Pagination did not terminate")

    def upload(self, project_id, workspace_id, title, filename, content):
        boundary = "P5" + uuid4().hex
        chunks = []
        for key, value in (("workspaceId", workspace_id), ("title", title)):
            chunks.append(f'--{boundary}\r\nContent-Disposition: form-data; name="{key}"\r\n\r\n{value}\r\n'.encode())
        chunks.append(f'--{boundary}\r\nContent-Disposition: form-data; name="file"; filename="{filename}"\r\nContent-Type: text/plain\r\n\r\n'.encode())
        chunks.extend([content.encode(), f"\r\n--{boundary}--\r\n".encode()])
        with self.open("POST", f"/api/v1/projects/{project_id}/documents", b"".join(chunks),
                       "multipart/form-data; boundary=" + boundary) as response:
            return unwrap(json.load(response))


def authenticate(client, register=False):
    if client.token:
        return
    email, password = os.getenv("AI_DEMO_EMAIL", ""), os.getenv("AI_DEMO_PASSWORD", "")
    if not email or not password:
        raise DemoError("Set AI_DEMO_EMAIL and AI_DEMO_PASSWORD, or AI_DEMO_TOKEN. Secrets are never stored in the manifest.")
    sign_in_demo_account(client, email, password, display_name="P5 Demo" if register else None)


def sign_in_demo_account(client, email, password, *, display_name=None):
    if display_name is not None:
        # Registration is explicit; ignore only an actual duplicate-account response.
        try:
            client.api("POST", "/api/v1/auth/register", {"email": email, "password": password, "displayName": display_name})
        except DemoError as exc:
            if "HTTP 409:" not in str(exc):
                raise
    data = client.api("POST", "/api/v1/auth/login", {"email": email, "password": password})
    if not isinstance(data, dict) or not data.get("accessToken"):
        raise DemoError("Login did not return data.accessToken")
    client.token = data["accessToken"]


def find_unique(items, field, value):
    matches = [item for item in items if item.get(field) == value]
    if len(matches) > 1:
        raise DemoError(f"Several demo records match {field}={value}; resolve duplicates before reseeding")
    return matches[0] if matches else None


def age_sql(project_id, issue_id):
    # UUID parsing prevents identifiers from turning into executable SQL.
    project_id, issue_id = str(UUID(project_id)), str(UUID(issue_id))
    return f"""BEGIN;
DO $guard$
BEGIN
  IF NOT EXISTS (
    SELECT 1 FROM core.issues i JOIN core.projects p ON p.id = i.project_id
    WHERE i.id = '{issue_id}'::uuid AND p.id = '{project_id}'::uuid
      AND p.identifier = 'P5DEMO' AND p.name = '{PROJECT}'
      AND p.description LIKE '%{MARKER}%' AND i.title = '[P5 Demo] Stale task'
      AND i.deleted = false AND p.deleted = false
  ) THEN RAISE EXCEPTION 'Refusing to age a task outside the managed P5 demo project'; END IF;
END $guard$;
UPDATE core.issues SET created_at = LEAST(created_at, now() - interval '8 days'),
  updated_at = now() - interval '8 days' WHERE id = '{issue_id}'::uuid;
UPDATE core.issue_activities SET created_at = now() - interval '8 days',
  updated_at = now() - interval '8 days' WHERE issue_id = '{issue_id}'::uuid;
UPDATE core.issue_comments SET created_at = now() - interval '8 days',
  updated_at = now() - interval '8 days' WHERE issue_id = '{issue_id}'::uuid;
COMMIT;
"""


def age_stale_task(project_id, issue_id):
    compose = BACKEND / "docker-compose.dev.yml"
    command = ["docker", "compose", "--project-directory", str(BACKEND), "-f", str(compose)]
    if (BACKEND / ".env").is_file():
        command += ["--env-file", str(BACKEND / ".env")]
    # The only direct business DB write in P5: a guarded demo timestamp adjustment.
    command += ["exec", "-T", "postgres", "sh", "-c",
                'exec psql -v ON_ERROR_STOP=1 -U "$POSTGRES_USER" -d "$POSTGRES_DB"']
    subprocess.run(command, input=age_sql(project_id, issue_id), text=True, check=True)


def add_demo_workspace_members(client, workspace_id, emails):
    path = f"/api/v1/workspaces/{workspace_id}/members"
    # Keep existing membership roles and make repeat seed runs safe.
    members_by_email = {
        member["email"].lower(): member for member in client.items(path) if member.get("email")
    }
    for email in emails:
        if email in members_by_email:
            continue
        try:
            members_by_email[email] = client.api("POST", path, {"email": email, "role": "MEMBER"})
        except DemoError as exc:
            raise DemoError(f"Could not add workspace member {email}: {exc}") from exc
    return members_by_email


def seed(client, today, age=True, *, member_emails=(), project_member_emails=()):
    member_emails = tuple(email.strip().lower() for email in member_emails)
    project_member_emails = tuple(email.strip().lower() for email in project_member_emails)
    workspace_emails = (*member_emails, *project_member_emails)
    if "" in workspace_emails:
        raise DemoError("A member email address cannot be blank")
    workspace = find_unique(client.items("/api/v1/workspaces", {"keyword": WORKSPACE}), "name", WORKSPACE)
    if workspace is None:
        workspace = client.api("POST", "/api/v1/workspaces", {"name": WORKSPACE, "description": MARKER})
    # Detail responses expose the ownership marker even if list DTOs omit it.
    workspace_id = str(UUID(workspace["id"]))
    detail = client.api("GET", f"/api/v1/workspaces/{workspace_id}")
    if MARKER not in (detail.get("description") or ""):
        raise DemoError("Workspace name collides with data not managed by this script")
    project = find_unique(client.items(f"/api/v1/workspaces/{workspace_id}/projects"), "identifier", "P5DEMO")
    if project is None:
        project = client.api("POST", f"/api/v1/workspaces/{workspace_id}/projects",
                             {"name": PROJECT, "identifier": "P5DEMO", "description": MARKER})
    project_id = str(UUID(project["id"]))
    detail = client.api("GET", f"/api/v1/projects/{project_id}")
    if detail.get("name") != PROJECT or MARKER not in (detail.get("description") or ""):
        raise DemoError("Project identifier collides with data not managed by this script")
    states = client.api("GET", f"/api/v1/projects/{project_id}/issue-states")
    state = next((s for s in states if s.get("name") == "TODO" and s.get("category") == "BACKLOG"), None)
    if state is None:
        raise DemoError("Demo project has no TODO/BACKLOG state")
    project_members_path = f"/api/v1/projects/{project_id}/members"
    members = list(client.items(project_members_path))
    if not members:
        raise DemoError("Demo project has no member to assign")
    assignee = next((m for m in members if m.get("email") == os.getenv("AI_DEMO_EMAIL")), members[0])["userId"]
    if workspace_emails:
        workspace_members = add_demo_workspace_members(client, workspace_id, workspace_emails)
        existing_user_ids = {member["userId"] for member in members}
        # Project membership requires a workspace membership first. Keep existing project roles on reruns.
        for email in project_member_emails:
            user_id = workspace_members[email]["userId"]
            if user_id not in existing_user_ids:
                client.api("POST", project_members_path, {"userId": user_id, "role": "DEVELOPER"})
                existing_user_ids.add(user_id)
    scenarios = [("Overdue task", -2), ("Due soon task", 2), ("Unassigned task", 14),
                 ("Stale task", 14), ("Blocked task", 7)]
    existing = list(client.items(f"/api/v1/projects/{project_id}/issues"))
    issues = {}
    for label, offset in scenarios:
        title = "[P5 Demo] " + label
        body = {"title": title, "description": MARKER + ": " + label,
                "priority": "HIGH", "stateId": state["id"],
                "assigneeIds": [] if label == "Unassigned task" else [assignee],
                "dueDate": (today + timedelta(days=offset)).isoformat()}
        issue = find_unique(existing, "title", title)
        if issue is None:
            issue = client.api("POST", f"/api/v1/projects/{project_id}/issues", body)
        else:
            current = client.api("GET", f"/api/v1/issues/{issue['id']}")
            if MARKER not in (current.get("description") or ""):
                raise DemoError("Task name collides with non-demo data")
            client.api("PATCH", f"/api/v1/issues/{issue['id']}",
                       {k: body[k] for k in ("title", "description", "priority", "dueDate")})
            client.api("PATCH", f"/api/v1/issues/{issue['id']}/state", {"stateId": state["id"]})
            client.api("PATCH", f"/api/v1/issues/{issue['id']}/assignees", {"assigneeIds": body["assigneeIds"]})
        issues[label] = str(UUID(issue["id"]))
    blocked = issues["Blocked task"]
    comment = "[P5 Demo] Blocked: waiting for the external authentication API contract."
    comments_path = f"/api/v1/issues/{blocked}/comments"
    comments = list(client.items(comments_path))
    if not find_unique(comments, "content", comment):
        # Update the exact comment from earlier seeds in place to avoid duplicating it.
        legacy_content = comment.replace("Blocked:", "\u88ab\u963b\u585e / Blocked:", 1)
        legacy = find_unique(comments, "content", legacy_content)
        if legacy is None:
            client.api("POST", comments_path, {"content": comment, "mentionedUserIds": []})
        else:
            client.api("PATCH", f"/api/v1/comments/{legacy['id']}", {"content": comment})
    documents = list(client.items(f"/api/v1/projects/{project_id}/documents", documents=True))
    uploaded = []
    for filename, title, text in [
        ("p5-login-requirements.txt", "[P5 Demo] Login requirements",
         "Users sign in with email and password. Project data is accessible only to authorised members. AI write actions require confirmation by the initiating user."),
        ("p5-risk-decisions.txt", "[P5 Demo] Risk decisions",
         "Review overdue tasks, tasks due within three days, unassigned tasks, tasks without updates for seven days, and explicitly blocked comments. Confirm proposed actions before execution."),
    ]:
        document = find_unique(documents, "title", title)
        if document is None:
            document = client.upload(project_id, workspace_id, title, filename, text)
        uploaded.append({"documentId": document["documentId"], "status": document.get("status")})
    if age:
        age_stale_task(project_id, issues["Stale task"])
    else:
        print("[SKIP] Stale timestamp adjustment omitted; the seven-day-stale scenario is NOT ready.", file=sys.stderr)
    return {"workspaceId": workspace_id, "projectId": project_id, "tasks": issues,
            "documents": uploaded, "seedDate": today.isoformat(), "staleScenarioReady": age}


def sse_events(lines):
    """Parse SSE fields, multiline JSON data, CRLF and keepalive comments."""
    event, data, seq = "message", [], None
    for raw in lines:
        line = raw.decode("utf-8").rstrip("\r\n")
        if not line:
            if data:
                yield event, json.loads("\n".join(data)), seq
            event, data, seq = "message", [], None
        elif not line.startswith(":"):
            field, _, value = line.partition(":")
            if value.startswith(" "):
                value = value[1:]
            if field == "event":
                event = value
            elif field == "data":
                data.append(value)
            elif field == "id":
                seq = value
    if data:
        raise DemoError("SSE ended with an incomplete event")


def smoke(client, body, min_agents=1, require_citation=False, require_action=False):
    seen, starts, completed, request_id, answered = set(), {}, set(), None, False
    started = time.monotonic()
    raw = json.dumps(body, ensure_ascii=False).encode()
    with client.open("POST", "/api/v1/ai/requests", raw, accept="text/event-stream") as response:
        if "text/event-stream" not in response.headers.get("Content-Type", ""):
            raise DemoError("Gateway did not return an SSE stream")
        for event, data, seq in sse_events(response):
            print(f"id: {seq}\nevent: {event}\ndata: {json.dumps(data, ensure_ascii=False)}\n", flush=True)
            if time.monotonic() - started > client.timeout:
                raise DemoError("SSE exceeded the configured smoke timeout")
            if event == "error":
                raise DemoError(f"AI error {data.get('code')}: {data.get('message')}")
            if not seen and event != "meta":
                raise DemoError("The first event must be meta")
            if event == "meta":
                if "meta" in seen:
                    raise DemoError("Duplicate meta event")
                request_id = data.get("requestId")
                if not request_id or data.get("projectId") != body["projectId"]:
                    raise DemoError("meta is missing requestId or has the wrong project")
            if data.get("requestId") != request_id:
                raise DemoError("SSE events refer to different requests")
            seen.add(event)
            if event == "agent.started":
                starts[data["agentRunId"]] = data["agentId"]
                if body.get("agentId") and data["agentId"] != body["agentId"]:
                    raise DemoError("Direct mode dispatched an unexpected agent")
            elif event == "agent.completed":
                run_id = data["agentRunId"]
                if run_id not in starts or data.get("status") != "SUCCEEDED":
                    raise DemoError("Agent completion is unmatched or unsuccessful")
                completed.add(run_id)
            elif event == "answer":
                answered = answered or bool(data.get("delta", "").strip())
            elif event == "done":
                if data.get("status") != "SUCCEEDED":
                    raise DemoError("Request did not finish successfully")
                if len(set(starts.values())) < min_agents or set(starts) != completed or not answered:
                    raise DemoError("Missing distinct agents, completions or nonempty answer")
                if require_citation and "citation" not in seen:
                    raise DemoError("No citation event")
                if require_action and "action_proposal" not in seen:
                    raise DemoError("No action proposal event")
                print(f"[OK] Gateway SSE completed with {len(starts)} agent run(s).", file=sys.stderr)
                return
    raise DemoError("SSE closed before done; this is not a successful smoke test")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("command", choices=["seed", "smoke"])
    parser.add_argument("--base-url", default=os.getenv("AI_DEMO_BASE_URL", "http://localhost:8080"))
    parser.add_argument("--timeout", type=int, default=180)
    parser.add_argument("--manifest", type=Path, default=BACKEND / "scripts/.local/ai-demo.json")
    parser.add_argument("--register", action="store_true", help="Explicitly register a dedicated local demo account")
    parser.add_argument("--member-email", action="append", default=[], metavar="EMAIL",
                        help="Add a registered user to the demo workspace as a MEMBER (repeatable; seed only)")
    parser.add_argument("--project-member-email", action="append", default=[], metavar="EMAIL",
                        help="Add a registered user to the demo workspace and project (repeatable; seed only)")
    parser.add_argument("--register-project-member", metavar="EMAIL",
                        help="Register a member using AI_DEMO_MEMBER_PASSWORD and add them to the demo project (seed only)")
    parser.add_argument("--skip-age", action="store_true", help="Skip SQL adjustment; stale scenario will be incomplete")
    parser.add_argument("--today", type=date.fromisoformat, default=date.today())
    parser.add_argument("--project-id", default=os.getenv("AI_DEMO_PROJECT_ID"))
    parser.add_argument("--task-id")
    parser.add_argument("--agent-id", choices=["progress", "knowledge", "risk", "planning"])
    parser.add_argument("--message", default="What risks need attention in this project, and what should we do?")
    parser.add_argument("--client-request-id", default=str(uuid4()))
    parser.add_argument("--min-agents", type=int, default=1)
    parser.add_argument("--require-citation", action="store_true")
    parser.add_argument("--require-action", action="store_true")
    args = parser.parse_args()
    if args.command != "seed" and (
        args.member_email or args.project_member_email or args.register_project_member is not None
    ):
        parser.error("Member options are only supported with seed")
    try:
        if args.timeout <= 0 or args.min_agents < 1:
            raise DemoError("Timeout and minimum agent count must be positive")
        register_member_email = None
        if args.register_project_member is not None:
            register_member_email = args.register_project_member.strip().lower()
            member_password = os.getenv("AI_DEMO_MEMBER_PASSWORD")
            if not register_member_email or not member_password:
                raise DemoError("Supply a member email and set AI_DEMO_MEMBER_PASSWORD to register the project member")
        client = Client(args.base_url, os.getenv("AI_DEMO_TOKEN", ""), args.timeout)
        authenticate(client, args.register)
        if args.command == "seed":
            if register_member_email is not None:
                # Verify that the member can sign in without replacing the owner's token.
                member_client = Client(args.base_url, timeout=args.timeout)
                sign_in_demo_account(member_client, register_member_email, member_password, display_name="Demo Member")
                args.project_member_email.append(register_member_email)
            result = seed(client, args.today, age=not args.skip_age, member_emails=args.member_email,
                          project_member_emails=args.project_member_email)
            args.manifest.parent.mkdir(parents=True, exist_ok=True)
            args.manifest.write_text(json.dumps(result, indent=2), encoding="utf-8")
            print(json.dumps(result, indent=2))
            print(f"[OK] Demo manifest: {args.manifest}. Check RAG indexing status before knowledge questions.", file=sys.stderr)
        else:
            project = args.project_id
            if not project and args.manifest.is_file():
                project = json.loads(args.manifest.read_text(encoding="utf-8"))["projectId"]
            if not project:
                raise DemoError("Run seed first, or supply --project-id")
            body = {"clientRequestId": str(UUID(args.client_request_id)), "projectId": str(UUID(project)), "message": args.message}
            if args.agent_id:
                body["agentId"] = args.agent_id
            if args.task_id:
                body["taskId"] = str(UUID(args.task_id))
            smoke(client, body, args.min_agents, args.require_citation, args.require_action)
    except (DemoError, ValueError, KeyError, OSError, subprocess.CalledProcessError) as exc:
        print(f"[FAIL] {exc}", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
