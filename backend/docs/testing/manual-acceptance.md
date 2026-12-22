# Manual acceptance checks

Use this guide after starting the application with the root [installation guide](../../../DEPLOY.md).
These checks use the running website and real APIs. They complement automated tests.

## Preparation

1. Follow [Seed Demo Data For testing](../../../README.md#seed-demo-data-for-testing).
2. Sign in as the demo owner and select **P5 Demo A Risk Workflow** in AI Assistant.
3. Check the five task scenarios and wait until both documents are indexed.
4. Record the tested commit, browser and date. Use disposable test data for writes.

The README seed command uses `--skip-age`. The stale task will not demonstrate
eight days of inactivity until it has been aged using the guarded procedure in
the [demo data guide](../deploy/demo-a-p5.md). Do not count an unaged task as a
successful stale-risk check. Dates are relative to the seed date.

The proposal prompts request approval before changes. The other prompts are read-only.
Natural-language phrasing, agent order and timings can vary. Assess evidence and
state changes, not exact wording or a fixed number of seconds. A direct-agent
API test does not establish that the automatic UI router chooses that agent.

## Progress

Send:

```text
Summarise the current progress of this project using task evidence. Cite relevant tasks. Reply in English. Do not create or modify anything.
```

Check the current task states, assignees and dates against the Board. Open a task
citation and confirm it identifies the correct task. Missing completion evidence
must not be reported as completed work. No task should be created or changed.

## Risk

Send:

```text
Identify the overdue, due-soon, unassigned, stale and explicitly blocked tasks in this project. Check task activity and comments. Cite relevant tasks. Reply in English. Do not modify anything.
```

Check each conclusion against the five seeded scenarios, including the blocker
comment and aged stale-task activity. A missing assignee is different from an
explicit blocker. Open cited tasks. An unseeded or unaged scenario is incomplete
test preparation, not evidence that detection passed.

## Document upload, retrieval and citations

In the project's Documents tab, upload a new small TXT file containing:

```text
Release Acceptance Guide
Verification code: ALMOND-QA-472
Deployment window: 24 November 2026, 14:00-15:00 Sydney time
Release approver: Morgan Lee
Rollback trigger: Login fails for five consecutive minutes
```

Wait for successful indexing, then send:

```text
According to the Release Acceptance Guide, what are the verification code, deployment window, release approver and rollback trigger? Retrieve the project document and cite its source. Reply in English. Do not create or modify anything.
```

Check all four values, open the document citation, compare the source text and
test the original-file download. Do not treat a listed filename or INDEXED status
alone as proof of content retrieval. Ask about an absent field and verify that
the answer acknowledges missing evidence instead of inventing a value.

For the existing seeded document, use:

```text
According to the project documents, how do users sign in, who can access project data, and who must confirm AI write actions? Cite document sources. Reply in English. Do not modify anything.
```

Expected evidence from **[P5 Demo] Login requirements**: email/password sign-in,
access restricted to authorised members, and confirmation by the initiating user.

## Task proposal, confirmation and History

Continue in the same chat used for Progress, Risk and document retrieval. If you
left AI Assistant to open a citation, reopen that conversation from History.
Send:

```text
Prepare one task proposal titled 'Review P5 demo acceptance evidence'. Description: Review the deployment, risk analysis and document retrieval results. Set priority Medium; leave assignee and due date unset. Show the proposal for my approval before creating it.
```

Check that **Planning** produces one confirmation card with the requested title,
description and **Medium** priority. Verify that the assignee and due date are unset.
Before confirmation, verify that the Board count has not increased. Use the
confirmation card once, then verify **Executed**, the created-task link and exactly
one new task with the reviewed fields. Refresh and reopen History: the execution
state and link must remain. Do not send another natural-language creation request
to test replay; it may be treated as a new proposal.

In a separate disposable proposal, reject it and confirm that no task was created.
Non-initiator confirmation and concurrent duplicate requests are automated/API
checks; a single browser click does not prove those race and permission cases.

## Automatic multi-agent routing

In AI Assistant, click **New chat** before each prompt and verify that
**P5 Demo A Risk Workflow** is selected. Check the Agent cards in the same answer
and record which agents completed. Require a complete answer, the expected agent
set in either order, and the evidence or action described below.

Before each standalone routing check, start a **New chat**, confirm that
**P5 Demo A Risk Workflow** is selected, and paste the full prompt. If the
expected agents do not appear, record which agents ran and retry the same prompt
once in a fresh chat. If the retry succeeds, record both outcomes.

Progress with Knowledge and Knowledge with Planning have completed with their
expected agent sets in previous runs. Verify the two Risk Analysis combinations
in the live UI.

### Progress and Knowledge

```text
Summarize the current progress from the task board. Then explain how users sign in and who can access project data according to the [P5 Demo] Login requirements document. Cite both the task board evidence and the document.
```

Expect **Progress** and **Knowledge** to complete. Check the progress summary
against the Board and open a task citation. The answer should identify email and
password for sign-in and restrict project data access to authorised members.
Open the citation to **[P5 Demo] Login requirements** and verify those details.

### Knowledge and Planning

```text
Read the [P5 Demo] Login requirements document. Based on it, draft one High-priority task titled Verify login and project access. Include acceptance criteria for sign-in and access permissions, cite the document, and show the proposal for confirmation.
```

Expect **Knowledge** and **Planning** to complete. Check the document citation
and verify that one confirmation card proposes **Verify login and project access**
with priority **High**. Its acceptance criteria should cover email-and-password
sign-in and access limited to authorised project members. Check the Board before
confirmation to make sure the proposal has not created a task. If this prompt
routes to Progress and Knowledge, record a routing failure for that attempt.

### Risk Analysis and Progress

```text
What could delay this project this week? Check for overdue tasks, tasks due in the next three days, tasks without an assignee, and blockers confirmed in recent comments. Cite the evidence for each risk. Then give me a short update on what is done and what is still in progress on the board. Please leave the board unchanged.
```

Expect **Risk Analysis** and **Progress** to complete. Verify that the answer
cites evidence for the risks and reports progress that matches the Board. The
comment on **[P5 Demo] Blocked task** should support the dependency on the external
authentication API contract. The Board should remain unchanged.

### Risk Analysis and Planning

```text
Which task is most likely to delay delivery? Compare overdue and blocked tasks using their deadlines and latest comments, and cite the evidence. Based on the biggest risk you find, propose one High-priority follow-up task with a clear acceptance criterion. Show me the draft for approval before creating it.
```

Expect **Risk Analysis** and **Planning** to complete. Verify the cited risk and
check that one confirmation card proposes a **High** priority follow-up linked to
that risk, with a clear acceptance criterion. Check the Board before confirmation
to make sure the proposal has not created a task.

## Conversation memory and deletion

In a new chat, send these messages in order:

```text
For this conversation, the release reference is QA-M28 and the review date is 25 November 2026. Acknowledge only. Do not create or modify anything.
```

```text
Move the review date to 27 November 2026. What are the current release reference and review date? Do not query project data or modify anything.
```

```text
Based only on this conversation, repeat the current release reference and review date. Do not query project data or modify anything.
```

Expect QA-M28 and 27 November 2026, including after refreshing the same conversation.
Start a new chat and ask what reference/date was specified in that conversation:
the previous chat's facts must not be presented as facts of the new chat.

Delete only this disposable chat using Delete chat and its confirmation dialog.
Refresh: it must remain absent while other conversations remain accessible.

## Latest conversation UI changes

- Open an existing chat, navigate to AI Usage and return through the AI Assistant
  sidebar link. The selected project and last conversation should restore.
- Refresh: saved answers, agent records and citations should remain.
- The message author should reflect the signed-in identity rather than a fixed name.
- History sources use compact links; document preview and task navigation must work.
- Choose New chat, navigate away and return: the old conversation must not reopen
  automatically. Saved conversations remain available through History.

## AI Usage and member limits

As the owner, check request rows, balances and agent/model breakdown. Open and
cancel both default-member and individual-member limit dialogs. Check that they
are fully visible and that closing them restores normal page scrolling and width.

For a controlled quota check, record the original member limit, set a small limit
on a disposable member, sign in as that member and submit an AI request. A rejected
request must not leave held tokens or increase settled usage. Raise the limit and
retry; after a successful request, verify Completed and settlement with Held back
at zero. Restore the original limit afterward. Ordinary members must not gain
administrator controls. Avoid repeated clicks while a request is settling.

## Recorded verification

Baseline: `a05532039422c188bdeaf0ba96f99010dc772d5f`, local checks on
21 November 2026 (Australia/Sydney), before these documentation edits.

| Check | Observed result | Scope |
|-------|-----------------|-------|
| Frontend | 444 tests passed; lint and production build passed | Existing suite with full repository fixtures |
| AI Orchestrator | 465 passed, 9 skipped | Dedicated PostgreSQL/Redis; opt-in model tests skipped |
| Billing | 450 passed, 3 skipped | Dedicated PostgreSQL/Redis; additional live Nacos/RabbitMQ checks not enabled |
| Java | 68 selected tests passed | Rate limiting, file access/download and RAG; not the full Maven suite |
| Demo scripts | 20 tests passed | Offline existing script tests |
| Four direct agents | Progress, Risk and Knowledge returned evidence; Planning returned a proposal | Real API/provider checks; proposal was not confirmed |
| Latest browser changes | Return/refresh restore, current author, document preview, New chat reset, limit-dialog open/cancel and scrolling passed | Chrome, demo owner; limits were not changed |

The live Knowledge check initially met a quota-admission rejection immediately
after a previous request; retry after settlement succeeded. This record does not
establish that concurrent quota admission is race-free. Test logs were retained
locally; no credentials are included here. The upload, confirmation, memory,
deletion and quota procedures above are a repeatable checklist, not a claim that
every step was rerun on this baseline. Repeat the relevant checks on the final
release commit and retain its own results.
