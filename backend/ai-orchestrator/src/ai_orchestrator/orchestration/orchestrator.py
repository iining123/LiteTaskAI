import asyncio
import json
import logging
import time
from dataclasses import dataclass
from datetime import UTC, datetime, timedelta
from pathlib import PurePosixPath
from typing import Any
from uuid import NAMESPACE_URL, UUID, uuid4, uuid5

from redis.asyncio import Redis

from ai_orchestrator.actions.service import ActionService
from ai_orchestrator.agents.dispatcher import AgentDispatcher
from ai_orchestrator.billing.events import BillingEvents
from ai_orchestrator.billing.port import AdmitRequest, BillingPort
from ai_orchestrator.context.base import ContextStrategy, MemoryContext, MemoryScope, TurnRecord
from ai_orchestrator.contracts.agent import AgentResult, AgentTask
from ai_orchestrator.contracts.api import CreateAiRequest
from ai_orchestrator.contracts.common import Notice, RunStatus, TokenUsage
from ai_orchestrator.contracts.sse_events import Done, Error, Meta, SseEvent
from ai_orchestrator.core.config_models import AppConfig, BudgetProfile
from ai_orchestrator.core.errors import AiError, ErrorCode
from ai_orchestrator.core.tasks import TaskSupervisor
from ai_orchestrator.core.tokens import estimate_tokens
from ai_orchestrator.identity.base import UserContext
from ai_orchestrator.identity.project_access import ProjectAccessChecker
from ai_orchestrator.model_gateway.types import ModelCallMeta
from ai_orchestrator.orchestration.intent import IntentClassifier
from ai_orchestrator.orchestration.planners.base import (
    AgentDispatch,
    HeldAction,
    Planner,
    PlannerDecision,
    PlannerState,
)
from ai_orchestrator.orchestration.planners.llm_planner import validate_decision
from ai_orchestrator.orchestration.runtime_budget import RuntimeBudget
from ai_orchestrator.orchestration.state_machine import RELEASE_ON, TERMINAL, RequestState
from ai_orchestrator.orchestration.synthesis import Synthesizer
from ai_orchestrator.orchestration.write_review import WriteReview
from ai_orchestrator.persistence import redis_keys
from ai_orchestrator.persistence.models import AiRequest
from ai_orchestrator.persistence.repositories import Repositories
from ai_orchestrator.persistence.repositories.requests import Transitioned
from ai_orchestrator.streaming.publisher import EventPublisher
from ai_orchestrator.tracing.tracer import Tracer, clip
from ai_orchestrator.usage.reporter import UsageReporter

log = logging.getLogger(__name__)
S = RequestState


__all__ = ["Orchestrator", "agent_instruction", "estimate_tokens"]


@dataclass
class Analysis:
    """What the analysis phase hands to synthesis and to the memory update."""

    memory: MemoryContext
    history_budget: int  # the whiteboard budget the memory was fitted to; the memory update measures against it
    mode: str | None = None  # intent result; None in direct mode or when analysis stopped before intent


def agent_instruction(planned: str, user_message: str) -> str:
    """Auto mode: the planner paraphrases, so the agent also receives the user's own words.

    Write-capable agents only propose writes that the user explicitly asked for; that intent
    must survive the planner's rewording.
    """
    return f"{planned}\n\nOriginal user request (verbatim, for reference only):\n{user_message}"


def plan_input(state: PlannerState) -> dict[str, Any]:
    """What the planner round was deciding from; the results themselves are in the AGENT steps."""
    return {
        "remainingSteps": state.remaining_steps,
        "remainingTokens": state.remaining_tokens,
        "writeDispatchesLeft": state.write_dispatches_left,
        "resultRunIds": [str(result.agent_run_id) for result in state.results],
        "heldActionIds": [str(action.action_id) for action in state.held_actions],
    }


def plan_output(decision: PlannerDecision) -> dict[str, Any]:
    return {
        "finish": decision.finish,
        "reason": decision.reason,
        "dispatch": [
            {
                "agentId": item.agent_id,
                "instruction": item.instruction,
                "useResultsOf": [str(ref) for ref in item.use_results_of],
            }
            for item in decision.dispatch
        ],
        "reviews": [
            {"actionId": str(item.action_id), "decision": item.decision, "reason": item.reason}
            for item in decision.reviews
        ],
    }


class Orchestrator:
    def __init__(
        self,
        config: AppConfig,
        access_checker: ProjectAccessChecker,
        billing: BillingPort,
        intent: IntentClassifier,
        planner: Planner,
        context_strategy: ContextStrategy,
        agent_dispatcher: AgentDispatcher,
        synthesizer: Synthesizer,
        events: EventPublisher,
        repositories: Repositories,
        usage_reporter: UsageReporter,
        redis: Redis,
        actions: ActionService,
        tracer: Tracer | None = None,
        billing_events: BillingEvents | None = None,
        tasks: TaskSupervisor | None = None,
    ) -> None:
        self._tracer = tracer or Tracer.off()
        # Background memory updates run here so shutdown cancels them; a test without one gets its own.
        self._tasks = tasks or TaskSupervisor()
        self._redis = redis
        self._actions = actions
        self._config = config
        self._access = access_checker
        self._billing = billing
        self._billing_events = billing_events or BillingEvents()
        self._intent = intent
        self._planner = planner
        self._context = context_strategy
        self._agents = agent_dispatcher
        self._synthesizer = synthesizer
        self._events = events
        self._repos = repositories
        self._usage_reporter = usage_reporter

    async def accept(self, user: UserContext, body: CreateAiRequest) -> UUID:

        existing = await self._repos.requests.find_by_client_request_id(user.user_id, body.client_request_id)
        if existing is not None:
            return await self._reuse(existing, user)
        if body.agent_id is not None:
            agent = self._config.agents.get(body.agent_id)
            if agent is None or not agent.enabled:
                raise AiError(ErrorCode.INVALID_ARGUMENT, "The requested agent does not exist or is disabled")

        key = redis_keys.user_running(user.user_id)
        acquired = False
        workspace_key: str | None = None
        workspace_acquired = False
        reservation_id: str | None = None
        admitted: AiRequest | None = None
        try:
            count = await self._redis.incr(key)
            acquired = True
            if count > self._config.budget.max_concurrent_requests_per_user:
                existing = await self._repos.requests.find_by_client_request_id(
                    user.user_id, body.client_request_id
                )
                if existing is None:
                    limit = self._config.budget.max_concurrent_requests_per_user
                    raise AiError(ErrorCode.TOO_MANY_REQUESTS, f"At most {limit} concurrent AI requests are allowed; please retry later")
                return await self._reuse(existing, user)
            access = await self._access.require(user, body.project_id)
            if body.agent_id:
                enabled_for = self._config.agents[body.agent_id].enabled_for
                if enabled_for is not None and str(access.workspace_id) not in enabled_for:
                    raise AiError(ErrorCode.PROJECT_FORBIDDEN, "This agent is not available in the current workspace")
            profile = self._config.budget.profiles["default"]

            workspace_key = redis_keys.workspace_running(access.workspace_id)
            running = await self._redis.incr(workspace_key)
            workspace_acquired = True
            limit = self._config.budget.max_concurrent_requests_per_workspace
            if running > limit:
                existing = await self._repos.requests.find_by_client_request_id(
                    user.user_id, body.client_request_id
                )
                if existing is not None:
                    return await self._reuse(existing, user)
                self._billing_events.emit("orch.concurrency.reject", "DENY", {
                    "running": running, "limit": limit,
                }, request_id=uuid5(NAMESPACE_URL, f"{user.user_id}:{body.client_request_id}"),
                    workspace_id=access.workspace_id, user_id=user.user_id, trace_id=user.trace_id)
                raise AiError(ErrorCode.WORKSPACE_TOO_MANY_REQUESTS,
                              "The team has too many active requests; please retry later")

            billing = await self._billing.admit(
                AdmitRequest(
                    request_id=uuid5(NAMESPACE_URL, f"{user.user_id}:{body.client_request_id}"),
                    workspace_id=access.workspace_id,
                    user_id=user.user_id,
                    capability=self._config.runtime.billing_capability,
                    mode="DIRECT" if body.agent_id else "CHAT",
                    max_tokens=min(self._config.budget.billing_hold_tokens, profile.max_tokens),
                )
            )
            reservation_id = billing.reservation_id
            if billing.decision != "ALLOW":
                code = ErrorCode(billing.reason_code) if billing.reason_code is not None else ErrorCode.BILLING_DENIED
                message = {
                    ErrorCode.WORKSPACE_QUOTA_EXHAUSTED: "The team's token allowance has been used up",
                    ErrorCode.MEMBER_QUOTA_EXHAUSTED: "Your token allowance has been used up; contact an administrator",
                }.get(code, "This AI request was not admitted")
                raise AiError(code, message)
            if billing.allowed_tokens is not None:
                profile = profile.model_copy(
                    update={"max_tokens": max(0, min(profile.max_tokens, billing.allowed_tokens))}
                )
            admission = await self._repos.requests.admit(
                client_request_id=body.client_request_id,
                user_id=user.user_id,
                workspace_id=access.workspace_id,
                project_id=body.project_id,
                conversation_id=body.conversation_id,
                message=body.message,
                message_tokens=estimate_tokens(body.message),
                task_id=body.task_id,
                requested_agent_id=body.agent_id,
                budget=profile.model_dump(),
                reservation_id=reservation_id,
            )
            if not admission.created:
                # HTTP billing reuses the winner's reservation. Legacy plugins may instead
                # allocate a separate temporary hold on each attempt; preserve their cleanup.
                if getattr(self._billing, "idempotent_admission", False):
                    reservation_id = None
                return await self._reuse(admission.request, user)
            admitted = admission.request

            await self._redis.set(
                redis_keys.request_state(admitted.id),
                json.dumps(
                    {
                        "message": body.message,
                        "userId": str(user.user_id),
                        "username": user.username,
                        "traceId": user.trace_id,
                    },
                    ensure_ascii=False,
                ),
            )
            await self._events.publish(
                Meta(
                    request_id=admitted.id,
                    conversation_id=admitted.conversation_id,
                    project_id=admitted.project_id,
                    mode="DIRECT" if body.agent_id else "AUTO",
                )
            )

            acquired = False
            workspace_acquired = False
            reservation_id = None
            return admitted.id
        except BaseException:
            if admitted is not None:
                failed = await self.move_to(
                    admitted.id,
                    S.FAILED,
                    reason="ADMISSION_FAILED",
                    event=Error(
                        request_id=admitted.id,
                        code=ErrorCode.INTERNAL,
                        message="Request initialization failed; please submit again",
                    ),
                    status="FAILED",
                    error_code=int(ErrorCode.INTERNAL),
                    finished_at=datetime.now(UTC),
                )
                if failed is not None:
                    # move_to has already released the reservation and the slot.
                    acquired = False
                    workspace_acquired = False
                    reservation_id = None
            raise
        finally:
            try:
                if reservation_id:
                    await self._billing.release(reservation_id, "ADMISSION_NOT_CREATED")
            finally:
                if acquired:
                    try:
                        await self._redis.decr(key)
                    finally:
                        if workspace_acquired and workspace_key is not None:
                            await self._redis.decr(workspace_key)

    async def _reuse(self, request: AiRequest, user: UserContext) -> UUID:
        if request.user_id != user.user_id:
            raise AiError(ErrorCode.PROJECT_FORBIDDEN, "The request does not belong to the current user")

        await self._access.require(user, request.project_id)
        if request.state in TERMINAL and not await self._redis.exists(
            redis_keys.request_events(request.id)
        ):
            raise AiError(ErrorCode.ACTION_EXPIRED, "Request events have expired; please submit again")
        return request.id

    async def run(self, request_id: UUID) -> None:

        if not await self._repos.requests.claim_for_run(request_id):
            return
        await self._run_admitted(request_id)

    async def _run_admitted(self, request_id: UUID) -> None:
        """Run a claimed request to a terminal state, holding its lease while it runs."""
        settling = asyncio.Event()
        runner = asyncio.current_task()
        assert runner is not None
        lease = asyncio.create_task(self._keep_lease(request_id, runner, settling), name=f"lease-{request_id}")
        try:
            await self._execute(request_id, settling)
        except (Exception, asyncio.CancelledError) as exc:
            settling.set()
            error = (
                exc
                if isinstance(exc, AiError)
                else AiError(ErrorCode.INTERNAL, "Request execution failed; please retry later")
            )
            if not isinstance(exc, AiError):
                log.exception("Request execution failed request_id=%s", request_id)
            await self.move_to(
                request_id,
                S.FAILED,
                reason="REQUEST_FAILED",
                event=Error(request_id=request_id, code=error.code, message=error.message),
                status="FAILED",
                error_code=int(error.code),
                finished_at=datetime.now(UTC),
            )
            if isinstance(exc, asyncio.CancelledError):
                raise
        finally:
            lease.cancel()
            await asyncio.gather(lease, return_exceptions=True)

    async def _execute(self, request_id: UUID, settling: asyncio.Event) -> None:
        raw_context = await self._redis.get(redis_keys.request_state(request_id))
        context = json.loads(raw_context) if raw_context else None
        request = await self._repos.requests.get(request_id)
        if request is None:
            raise AiError(ErrorCode.NOT_FOUND, "Request record not found")
        if context is None:
            raise AiError(ErrorCode.INTERNAL, "Request context was lost; please submit again")
        message = context["message"]
        profile = BudgetProfile.model_validate(request.budget)
        meta = ModelCallMeta(request_id, request.user_id, request.workspace_id, request.project_id)
        scope = MemoryScope(
            conversation_id=request.conversation_id,
            user_id=request.user_id,
            workspace_id=request.workspace_id,
            project_id=request.project_id,
            request_id=request.id,
            started_at=request.started_at,
            trace_id=context.get("traceId"),
        )
        # Anchor A: the conversation's notes and recent turns, fitted to the history budget.
        analysis = Analysis(await self._context.build(scope, profile.history_tokens), profile.history_tokens)
        results: list[AgentResult] = []
        review = WriteReview()
        partial = await self._analyze(request, context, profile, meta, analysis, results, review)
        partial = partial or any(result.status != "SUCCEEDED" for result in results)
        await self._hold(results, review)  # actions from a round cut short by the deadline
        if request.requested_agent_id:
            review.keep_all()  # direct mode: no planner to review; the user picked this agent
        else:
            await self._actions.withdraw(review.withdraw_unreviewed(), "Not reviewed before the analysis stopped")
        reason = "ANALYSIS_PARTIAL" if partial else "ANALYSIS_DONE"
        if await self.move_to(request_id, S.SYNTHESIZING, reason=reason) is None:
            return  # Cancelled or failed elsewhere while analysing.

        async with (
            asyncio.timeout(profile.max_duration_seconds),
            self._tracer.step(
                request_id, "SYNTHESIS", "synthesizer", prompt_version=self._prompt_version("synthesis"),
                input={
                    "partial": partial,
                    "resultRunIds": [str(result.agent_run_id) for result in results],
                    "actions": review.outcome(),
                },
            ) as trace,
        ):
            answer = await self._synthesizer.run(
                request_id=request_id,
                user_message=message,
                memory=analysis.memory,
                results=results,
                partial=partial,
                meta=meta,
                actions=review.outcome(),
            )
            trace.output = {"answer": clip(answer)}
        status: RunStatus = "PARTIAL" if partial else "SUCCEEDED"
        tokens, result = await self._save_result(request, answer, results, list(review.kept))
        # Only now, with the analysis finished and the answer saved, do reviewed actions reach the user.
        await self._actions.release(list(review.kept))
        settling.set()
        moved = await self.move_to(
            request_id,
            S.COMPLETED,
            reason="ANSWER_SAVED",
            event=Done(request_id=request_id, status=status, tokens=tokens),
            status=status,
            result=result,
            finished_at=datetime.now(UTC),
        )
        if moved is not None:
            # Anchor B: fold the oldest turns into the notes once the whiteboard is nearly full, in the background.
            # Not in _settle: failed and cancelled requests settle too, with no answer to fold.
            turn = TurnRecord(
                scope=scope, mode=analysis.mode, status="PARTIAL" if partial else "SUCCEEDED",
                token_budget=analysis.history_budget,
            )
            self._tasks.spawn(self._context.after_turn(turn), name=f"memory:{request.conversation_id}")

    async def move_to(
        self,
        request_id: UUID,
        target: RequestState,
        *,
        reason: str,
        event: SseEvent | None = None,
        status: str | None = None,
        result: dict | None = None,
        error_code: int | None = None,
        finished_at: datetime | None = None,
    ) -> Transitioned | None:
        """Change a request's state and run the side effects that belong to the target state.

        Callers say where the request goes and why; the state machine decides whether it may go
        there now (None means it may not, usually because a cancel, the sweeper or another
        instance moved it first), and this method decides what has to happen once it is there.
        """
        moved = await self._repos.requests.transition(
            request_id, target, reason=reason,
            status=status, result=result, error_code=error_code, finished_at=finished_at,
        )
        if moved is None:
            log.info("Request %s not moved to %s (%s): state changed elsewhere", request_id, target, reason)
            return None
        if target in TERMINAL:
            await self._settle(moved, reason, event)
        return moved

    async def _settle(self, moved: Transitioned, reason: str, event: SseEvent | None) -> None:
        """Side effects of reaching a terminal state; each one runs even if an earlier one fails.

        The state is already committed, so a failure here is logged rather than raised: raising
        would only make the caller try to fail a request that is already finished.
        """
        request_id = moved.request_id

        async def notify() -> None:
            if event is None:
                return
            try:
                await self._events.publish(event)
            except Exception:
                if moved.to_state is not S.COMPLETED:
                    raise
                log.exception("Terminal event delivery failed request_id=%s", request_id)
                await self._events.publish(
                    Error(
                        request_id=request_id,
                        code=ErrorCode.UPSTREAM_UNAVAILABLE,
                        message="Results were saved but completion delivery failed; "
                        "retry with the original clientRequestId",
                    )
                )

        async def release() -> None:
            if moved.to_state in RELEASE_ON and moved.reservation_id:
                await self._billing.release(moved.reservation_id, reason)

        async def withdraw_actions() -> None:
            if moved.to_state in RELEASE_ON:
                await self._actions.withdraw_open(request_id, f"Request {moved.to_state.lower()}: {reason}")

        async def report() -> None:
            # terminationReason is the transition's reason, unchanged (billing spec 3.2).
            context = json.loads(await self._redis.get(redis_keys.request_state(request_id)) or "{}")
            await self._usage_reporter.report(request_id, reason, trace_id=context.get("traceId"))

        async def close() -> None:
            await self._close(request_id)

        async def free_slot() -> None:
            try:
                await self._redis.decr(redis_keys.user_running(moved.user_id))
            finally:
                request = await self._repos.requests.get(request_id)
                if request is not None:
                    await self._redis.decr(redis_keys.workspace_running(request.workspace_id))

        for step in (notify, release, withdraw_actions, report, close, free_slot):
            try:
                await step()
            except Exception:
                log.exception("Terminal step %s failed request_id=%s", step.__name__, request_id)

    async def _keep_lease(self, request_id: UUID, runner: asyncio.Task, settling: asyncio.Event) -> None:
        """Renew the lease while the request runs; stop the run when the lease is lost.

        Losing the lease means another party (a user cancel, the stale-request sweeper) has
        already moved the request to a terminal state and settled it, so the run must stop.
        """
        while True:
            await asyncio.sleep(self._config.runtime.request_heartbeat_seconds)
            try:
                alive = await self._repos.requests.heartbeat(request_id)
            except Exception:
                log.warning("Lease renewal failed request_id=%s", request_id, exc_info=True)
                continue
            if not alive and not settling.is_set():
                log.warning("Lease lost, stopping request_id=%s", request_id)
                runner.cancel()
                return

    async def _analyze(
        self,
        request: AiRequest,
        context: dict,
        profile: BudgetProfile,
        meta: ModelCallMeta,
        analysis: Analysis,
        results: list[AgentResult],
        review: WriteReview,
    ) -> bool:
        budget = RuntimeBudget.from_profile(profile, None)
        started = time.monotonic()
        if budget.exhausted_reason():
            return True
        try:
            async with asyncio.timeout_at(budget.deadline) as timeout:
                if request.requested_agent_id:
                    await self._dispatch(
                        request,
                        [AgentDispatch(request.requested_agent_id, context["message"])],
                        results,
                        context,
                        budget,
                    )
                    await self._hold(results, review)
                    return False
                async with self._tracer.step(
                    request.id, "INTENT", "intent", prompt_version=self._prompt_version("intent"),
                ) as trace:
                    mode = await self._intent.classify(context["message"], analysis.memory, meta)
                    trace.output = {"mode": mode}
                    if mode not in self._config.modes:
                        mode = "CHAT"
                        trace.output["usedMode"] = mode
                analysis.mode = mode
                await self._repos.requests.update(request.id, mode=mode)
                mode_config = self._config.modes[mode]
                selected = self._config.budget.profiles[mode_config.budget_profile]
                budget.max_tokens = min(budget.max_tokens, selected.max_tokens)
                budget.max_steps = min(budget.max_steps, selected.max_steps)
                budget.max_parallel_agents = min(budget.max_parallel_agents, selected.max_parallel_agents)
                budget.deadline = min(budget.deadline, started + selected.max_duration_seconds)
                timeout.reschedule(budget.deadline)
                analysis.history_budget = min(profile.history_tokens, selected.history_tokens)
                analysis.memory = self._context.trim(analysis.memory, analysis.history_budget)
                available = []
                for name in mode_config.agents:
                    agent = self._config.agents[name]
                    if agent.enabled and (
                        agent.enabled_for is None or str(request.workspace_id) in agent.enabled_for
                    ):
                        available.append(agent)
                if not available:
                    return True
                write_agents = frozenset(agent.id for agent in available if self._config.can_write(agent.id))
                write_dispatch_limit = 1 + self._config.runtime.write_agent_reworks
                while True:
                    budget.used_tokens = (await self._usage_tokens(request.id)).total
                    if budget.exhausted_reason():
                        return True
                    eligible = [
                        agent for agent in available
                        if agent.max_runs_per_request is None
                        or sum(result.agent_id == agent.id for result in results) < agent.max_runs_per_request
                    ]
                    if not eligible:
                        return False
                    state = PlannerState(
                        mode,
                        context["message"],
                        analysis.memory,
                        eligible,
                        results,
                        budget.remaining_tokens,
                        budget.max_steps - budget.steps,
                        budget.max_parallel_agents,
                        list(review.held.values()),
                        write_agents,
                        write_dispatch_limit - review.write_dispatches,
                    )
                    # The agents this round dispatches are recorded under it.
                    async with self._tracer.step(
                        request.id, "PLAN", "planner", round=budget.steps + 1,
                        prompt_version=self._prompt_version("planner"), input=plan_input(state),
                    ) as plan:
                        decision = await self._planner.decide(state, meta)
                        plan.output = plan_output(decision)
                        validate_decision(decision, state)
                        budget.next_step()
                        for action_id, reason in review.apply(decision.reviews).items():
                            await self._actions.withdraw([action_id], reason)
                        if decision.finish:
                            return False
                        budget.used_tokens = (await self._usage_tokens(request.id)).total
                        if budget.remaining_tokens == 0 or time.monotonic() >= budget.deadline:
                            return True
                        if any(item.agent_id in write_agents for item in decision.dispatch):
                            review.write_dispatches += 1
                        replies = await self._dispatch(
                            request, decision.dispatch, results, context, budget, review.rework_note()
                        )
                        await self._hold(results, review)
                        if any(reply.status in ("FAILED", "CANCELLED") for reply in replies):
                            return True
        except TimeoutError:
            return True

    def _prompt_version(self, prompt: str) -> str:
        return PurePosixPath(getattr(self._config.runtime.prompts, prompt)).name

    async def _hold(self, results: list[AgentResult], review: WriteReview) -> None:
        """Track write actions agents proposed since the last call; they wait for review."""
        for result in results:
            for action_id in result.action_ids:
                if review.known(action_id):
                    continue
                row = await self._repos.actions.get(action_id)
                if row is None:
                    continue
                review.held[action_id] = HeldAction(
                    action_id, result.agent_id, result.agent_run_id, row.tool_id, row.summary, row.args
                )

    async def _save_result(
        self,
        request: AiRequest,
        answer: str,
        results: list[AgentResult],
        action_ids: list[UUID],
    ) -> tuple[TokenUsage, dict]:
        tokens = await self._usage_tokens(request.id)
        await self._repos.conversations.add_message(
            conversation_id=request.conversation_id,
            workspace_id=request.workspace_id,
            role="ASSISTANT",
            content=answer,
            tokens=estimate_tokens(answer),
            request_id=request.id,
        )
        citations = {c.id: c for result in results for c in result.citations}
        result = {
            "answer": answer,
            "citations": [c.model_dump(mode="json", by_alias=True) for c in citations.values()],
            "actionIds": [str(action_id) for action_id in action_ids],
            "tokens": tokens.model_dump(mode="json", by_alias=True),
        }
        return tokens, result

    async def _dispatch(
        self,
        request: AiRequest,
        dispatches: list[AgentDispatch],
        results: list[AgentResult],
        context: dict,
        budget: RuntimeBudget,
        rework_note: str | None = None,
    ) -> list[AgentResult]:
        known = {result.agent_run_id: result for result in results}

        def instruction(item: AgentDispatch) -> str:
            if request.requested_agent_id:
                return item.instruction
            text = agent_instruction(item.instruction, context["message"])
            if rework_note and self._config.can_write(item.agent_id):
                text += "\n\n" + rework_note
            return text

        deadline = datetime.now(UTC) + timedelta(seconds=max(0, budget.deadline - time.monotonic()))
        tasks = [
            AgentTask(
                request_id=request.id,
                agent_run_id=uuid4(),
                agent_id=item.agent_id,
                instruction=instruction(item),
                workspace_id=request.workspace_id,
                user_id=request.user_id,
                username=context.get("username"),
                trace_id=context["traceId"],
                project_id=request.project_id,
                task_id=request.task_id,
                upstream_results=[known[ref] for ref in item.use_results_of],
                deadline=deadline,
            )
            for item in dispatches
        ]

        async def execute(task: AgentTask) -> AgentResult:
            try:
                reply = await self._agents.run(task)
            except (AiError, TimeoutError) as exc:
                if isinstance(exc, AiError) and exc.code != ErrorCode.UPSTREAM_UNAVAILABLE:
                    raise
                log.warning("Agent unavailable agent_id=%s run_id=%s", task.agent_id, task.agent_run_id)
                reply = AgentResult(
                    request_id=task.request_id,
                    agent_run_id=task.agent_run_id,
                    agent_id=task.agent_id,
                    status="FAILED",
                    notices=[Notice(
                        kind="PARTIAL_SOURCE_FAILURE",
                        message=f"Analysis from agent '{task.agent_id}' could not be completed.",
                    )],
                )
            if (reply.request_id, reply.agent_run_id, reply.agent_id) != (
                task.request_id,
                task.agent_run_id,
                task.agent_id,
            ):
                raise AiError(ErrorCode.INTERNAL, "Agent result does not match the dispatched task")

            results.append(reply)
            return reply

        running = [asyncio.create_task(execute(task)) for task in tasks]
        try:
            replies = await asyncio.gather(*running)
        finally:
            for job in running:
                if not job.done():
                    job.cancel()
            await asyncio.gather(*running, return_exceptions=True)
        if results and all(result.status in ("FAILED", "CANCELLED") for result in results):
            raise AiError(ErrorCode.UPSTREAM_UNAVAILABLE, "No agent analysis could be completed. Please try again.")
        return list(replies)

    async def _usage_tokens(self, request_id: UUID) -> TokenUsage:
        total = TokenUsage()
        for row in await self._repos.usage.list_for_request(request_id):
            if row.kind == "MODEL":
                total += TokenUsage(
                    input_cache_hit=row.input_cache_hit_tokens or 0,
                    input_cache_miss=row.input_cache_miss_tokens or 0,
                    output=row.output_tokens or 0,
                    reasoning=row.reasoning_tokens or 0,
                )
        return total

    async def _close(self, request_id: UUID) -> None:
        try:
            await self._events.close(request_id)
        finally:
            await self._redis.expire(
                redis_keys.request_state(request_id), redis_keys.RETAIN_AFTER_FINISH_SECONDS
            )

    async def run_stale_request_sweeper(self) -> None:
        """Background job: fail requests whose owner stopped, so their slot and reservation return."""
        while True:
            try:
                await self.sweep_stale_requests()
            except Exception:
                log.exception("Stale request sweep failed")
            await asyncio.sleep(self._config.runtime.stale_sweep_interval_seconds)

    async def sweep_stale_requests(self) -> int:
        stale = await self._repos.requests.list_stale(
            stale_after=timedelta(seconds=self._config.runtime.request_stale_after_seconds)
        )
        swept = 0
        for request in stale:
            moved = await self.move_to(
                request.id,
                S.FAILED,
                reason="STALE_REQUEST",
                event=Error(
                    request_id=request.id,
                    code=ErrorCode.INTERNAL,
                    message="The request stopped responding; please submit again",
                ),
                status="FAILED",
                error_code=int(ErrorCode.INTERNAL),
                finished_at=datetime.now(UTC),
            )
            if moved is not None:
                log.warning("Stale request failed request_id=%s from_state=%s", request.id, moved.from_state)
                swept += 1
        return swept

    async def cancel(self, request_id: UUID, user: UserContext) -> None:
        """Cancel a request of the current user; cancelling a finished request does nothing.

        The instance running it notices on its next lease renewal and stops.
        """
        request = await self._repos.requests.get(request_id)
        if request is None or request.user_id != user.user_id:
            raise AiError(ErrorCode.NOT_FOUND, "Request not found")
        if request.state in TERMINAL:
            return
        await self.move_to(
            request_id,
            S.CANCELLED,
            reason="USER_CANCELLED",
            event=Done(request_id=request_id, status="CANCELLED", tokens=await self._usage_tokens(request_id)),
            status="CANCELLED",
            finished_at=datetime.now(UTC),
        )
