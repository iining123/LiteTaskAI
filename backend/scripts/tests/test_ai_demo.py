"""Offline P5 checks: malformed/failed streams must not masquerade as a pass."""
import contextlib
from datetime import date
import importlib.util
import io
import json
from pathlib import Path
import unittest
from unittest.mock import Mock, patch
from uuid import uuid4

SCRIPT = Path(__file__).resolve().parents[1] / "ai_demo.py"
spec = importlib.util.spec_from_file_location("ai_demo", SCRIPT)
demo = importlib.util.module_from_spec(spec)
spec.loader.exec_module(demo)


def event(name, data):
    return f"event: {name}\r\ndata: {json.dumps(data)}\r\n\r\n".encode()


class Stream(io.BytesIO):
    headers = {"Content-Type": "text/event-stream"}


class StreamClient:
    timeout = 10

    def __init__(self, raw):
        self.raw = raw

    def open(self, *args, **kwargs):
        return Stream(self.raw)


class SmokeTests(unittest.TestCase):
    def setUp(self):
        self.project = str(uuid4())
        self.body = {"projectId": self.project, "clientRequestId": str(uuid4()), "message": "Risk?"}
        self.common = {"requestId": str(uuid4()), "schemaVersion": 1}

    def stream(self, done="SUCCEEDED", agent="progress", citation=False):
        run = str(uuid4())
        data = event("meta", {**self.common, "projectId": self.project})
        data += event("agent.started", {**self.common, "agentRunId": run, "agentId": agent})
        data += event("agent.completed", {**self.common, "agentRunId": run, "status": "SUCCEEDED"})
        data += event("answer", {**self.common, "delta": "Supported response"})
        if citation:
            data += event("citation", {**self.common, "citation": {"id": "task-1"}})
        if done:
            data += event("done", {**self.common, "status": done})
        return data

    def run_smoke(self, raw, **kwargs):
        with contextlib.redirect_stdout(io.StringIO()), contextlib.redirect_stderr(io.StringIO()):
            return demo.smoke(StreamClient(raw), self.body, **kwargs)

    def test_successful_stream(self):
        self.run_smoke(self.stream(citation=True), require_citation=True)

    def test_disconnect_is_not_success(self):
        with self.assertRaisesRegex(demo.DemoError, "before done"):
            self.run_smoke(self.stream(done=None))

    def test_partial_request_is_not_success(self):
        with self.assertRaisesRegex(demo.DemoError, "finish successfully"):
            self.run_smoke(self.stream(done="PARTIAL"))

    def test_error_event_is_failure(self):
        with self.assertRaisesRegex(demo.DemoError, "AI error 50301"):
            self.run_smoke(event("error", {**self.common, "code": 50301, "message": "Unavailable"}))

    def test_missing_citation_is_failure(self):
        with self.assertRaisesRegex(demo.DemoError, "No citation"):
            self.run_smoke(self.stream(), require_citation=True)

    def test_missing_action_is_failure(self):
        with self.assertRaisesRegex(demo.DemoError, "No action"):
            self.run_smoke(self.stream(), require_action=True)

    def test_auto_mode_requires_distinct_agents(self):
        with self.assertRaisesRegex(demo.DemoError, "Missing distinct"):
            self.run_smoke(self.stream(), min_agents=2)

    def test_direct_mode_cannot_dispatch_wrong_agent(self):
        self.body["agentId"] = "progress"
        with self.assertRaisesRegex(demo.DemoError, "unexpected agent"):
            self.run_smoke(self.stream(agent="planning"))

    def test_cross_request_stream_is_rejected(self):
        raw = self.stream().replace(self.common["requestId"].encode(), str(uuid4()).encode(), 1)
        with self.assertRaisesRegex(demo.DemoError, "different requests"):
            self.run_smoke(raw)

    def test_comments_and_multiline_data(self):
        lines = [b": ping\r\n", b"\r\n", b"id: 1\n", b"event: meta\n", b'data: {"a":\n', b"data: 1}\n", b"\n"]
        self.assertEqual(list(demo.sse_events(lines)), [("meta", {"a": 1}, "1")])

    def test_incomplete_frame_rejected(self):
        with self.assertRaisesRegex(demo.DemoError, "incomplete"):
            list(demo.sse_events([b"event: done\n", b'data: {"status":"SUCCEEDED"}\n']))


class SeedClient:
    """Business API double; keeps state to exercise a second seed run."""
    def __init__(self):
        self.workspace = None
        self.project = None
        self.tasks, self.comments, self.documents = [], [], []
        self.posts = []
        self.user = str(uuid4())
        self.state = str(uuid4())
        # Workspace members are scoped separately from the demo project's assignee list.
        self.workspace_members = [{"userId": self.user, "email": "demo@test.invalid", "role": "OWNER"}]
        self.project_members = [{"userId": self.user, "email": "demo@test.invalid", "role": "PROJECT_ADMIN"}]

    def items(self, path, query=None, documents=False):
        if path.endswith("/workspaces"):
            return iter([self.workspace] if self.workspace else [])
        if path.endswith("/projects"):
            return iter([self.project] if self.project else [])
        if path.endswith("/members") and "/workspaces/" in path:
            return iter(self.workspace_members)
        if path.endswith("/members"):
            return iter(self.project_members)
        if path.endswith("/issues"):
            return iter(self.tasks)
        if path.endswith("/comments"):
            return iter(self.comments)
        if path.endswith("/documents"):
            self.last_documents_flag = documents
            return iter(self.documents)
        raise AssertionError(path)

    def api(self, method, path, body=None):
        if method == "GET":
            if path.endswith("/issue-states"):
                return [{"id": self.state, "name": "TODO", "category": "BACKLOG"}]
            if "/workspaces/" in path:
                return self.workspace
            if "/projects/" in path:
                return self.project
            return next(t for t in self.tasks if path.endswith(t["id"]))
        if method == "PATCH":
            records = self.comments if path.startswith("/api/v1/comments/") else self.tasks
            record = next(entry for entry in records if entry["id"] in path)
            record.update(body)
            return record
        self.posts.append(path)
        value = {"id": str(uuid4()), **body}
        if path.endswith("/workspaces"):
            self.workspace = value
        elif path.endswith("/members") and "/workspaces/" in path:
            value["userId"] = str(uuid4())
            self.workspace_members.append(value)
        elif path.endswith("/members") and "/projects/" in path:
            # The real project API requires the workspace membership to exist first.
            workspace_member = next(member for member in self.workspace_members if member["userId"] == body["userId"])
            value["email"] = workspace_member["email"]
            self.project_members.append(value)
        elif path.endswith("/projects"):
            self.project = value
        elif path.endswith("/issues"):
            self.tasks.append(value)
        elif path.endswith("/comments"):
            self.comments.append(value)
        else:
            raise AssertionError(path)
        return value

    def upload(self, project_id, workspace_id, title, filename, content):
        value = {"documentId": str(uuid4()), "title": title, "status": "PENDING"}
        self.documents.append(value)
        return value


class SeedTests(unittest.TestCase):
    def test_reseed_does_not_duplicate_data_and_refreshes_relative_dates(self):
        client = SeedClient()
        with patch.object(demo, "age_stale_task") as age:
            first = demo.seed(client, date(2026, 10, 13))
            second = demo.seed(client, date(2026, 10, 14))
        self.assertEqual(first["projectId"], second["projectId"])
        self.assertEqual(first["tasks"], second["tasks"])
        self.assertEqual(len(client.tasks), 5)
        self.assertEqual(len(client.comments), 1)
        self.assertEqual(len(client.documents), 2)
        self.assertEqual(age.call_count, 2)
        self.assertTrue(client.last_documents_flag)
        unassigned = next(t for t in client.tasks if "Unassigned" in t["title"])
        self.assertEqual(unassigned["assigneeIds"], [])
        overdue = next(t for t in client.tasks if "Overdue" in t["title"])
        self.assertEqual(overdue["dueDate"], "2026-10-12")

    def test_reseed_translates_the_previous_demo_comment_in_place(self):
        client = SeedClient()
        today = date(2026, 10, 13)
        with patch.object(demo, "age_stale_task"):
            demo.seed(client, today)
            original = client.comments[0]
            original_id = original["id"]
            # Simulate a workspace seeded before the comment became English-only.
            original["content"] = (
                "[P5 Demo] \u88ab\u963b\u585e / Blocked: waiting for the external authentication API contract."
            )
            custom = {"id": str(uuid4()), "content": "Waiting for someone to review my change."}
            client.comments.append(custom.copy())
            demo.seed(client, today)
            demo.seed(client, today)

        self.assertEqual(len(client.comments), 2)
        self.assertEqual(client.comments[0]["id"], original_id)
        self.assertEqual(client.comments[0]["content"],
                         "[P5 Demo] Blocked: waiting for the external authentication API contract.")
        self.assertEqual(client.comments[1], custom)

    def test_seed_adds_registered_workspace_members_once_and_keeps_existing_roles(self):
        client = SeedClient()
        today = date(2026, 10, 13)
        result = demo.seed(client, today, age=False,
                           member_emails=(" BOB@test.invalid ", "bob@test.invalid", "demo@test.invalid"))
        demo.seed(client, today, age=False, member_emails=("bob@test.invalid",))

        self.assertEqual(client.posts.count(f"/api/v1/workspaces/{result['workspaceId']}/members"), 1)
        self.assertEqual({member["email"]: member["role"] for member in client.workspace_members},
                         {"demo@test.invalid": "OWNER", "bob@test.invalid": "MEMBER"})

    def test_seed_adds_an_existing_workspace_member_to_the_project_once(self):
        client = SeedClient()
        today = date(2026, 10, 13)
        with patch.object(demo, "age_stale_task"):
            result = demo.seed(client, today, member_emails=("bob@test.invalid",))
            demo.seed(client, today, project_member_emails=(" Bob@test.invalid ", "bob@test.invalid"))
            demo.seed(client, today, project_member_emails=("bob@test.invalid", "demo@test.invalid"))

        self.assertEqual(client.posts.count(f"/api/v1/workspaces/{result['workspaceId']}/members"), 1)
        self.assertEqual(client.posts.count(f"/api/v1/projects/{result['projectId']}/members"), 1)
        self.assertEqual({member["email"]: member["role"] for member in client.project_members},
                         {"demo@test.invalid": "PROJECT_ADMIN", "bob@test.invalid": "DEVELOPER"})

    def test_seed_cli_registers_and_adds_a_new_project_member_in_one_run(self):
        owner = SeedClient()
        member_api = Mock()
        member_api.api.side_effect = [None, {"accessToken": "member-test-token"}]
        args = ["ai_demo.py", "seed", "--register", "--skip-age", "--register-project-member",
                "bob@test.invalid", "--manifest", "demo-test.json"]
        member_credentials = {"email": "bob@test.invalid", "password": "test-member-password"}
        # Exercise CLI wiring with an in-memory manifest and no live Gateway requests.
        with (patch.object(demo, "Client", side_effect=(owner, member_api)),
              patch.object(demo, "authenticate") as authenticate,
              patch.object(demo, "Path"), patch.object(demo.sys, "argv", args),
              patch.dict(demo.os.environ, {"AI_DEMO_MEMBER_PASSWORD": member_credentials["password"]}, clear=True),
              contextlib.redirect_stdout(io.StringIO()), contextlib.redirect_stderr(io.StringIO())):
            self.assertEqual(demo.main(), 0)

        authenticate.assert_called_once_with(owner, True)
        self.assertEqual([record.args for record in member_api.api.call_args_list], [
            ("POST", "/api/v1/auth/register", {**member_credentials, "displayName": "Demo Member"}),
            ("POST", "/api/v1/auth/login", member_credentials),
        ])
        self.assertEqual(owner.workspace_members[-1]["role"], "MEMBER")
        self.assertEqual(owner.project_members[-1]["role"], "DEVELOPER")
        self.assertEqual(owner.workspace_members[-1]["userId"], owner.project_members[-1]["userId"])

    def test_colliding_workspace_is_not_modified(self):
        client = SeedClient()
        client.workspace = {"id": str(uuid4()), "name": demo.WORKSPACE, "description": "Real work"}
        with self.assertRaisesRegex(demo.DemoError, "collides"):
            demo.seed(client, date(2026, 10, 13), member_emails=("bob@test.invalid",))
        self.assertEqual(client.posts, [])

    def test_sql_rejects_untrusted_identifiers(self):
        with self.assertRaises(ValueError):
            demo.age_sql("'; DROP TABLE core.issues; --", str(uuid4()))

    def test_local_gateway_only(self):
        with self.assertRaisesRegex(demo.DemoError, "local Gateway"):
            demo.Client("https://example.com")

    def test_business_error_envelope_is_failure(self):
        with self.assertRaisesRegex(demo.DemoError, "API error"):
            demo.unwrap({"code": 40301, "message": "Forbidden", "data": None})


if __name__ == "__main__":
    unittest.main()
