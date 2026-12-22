import json
from uuid import UUID

from ai_orchestrator.context.base import MemoryContext
from ai_orchestrator.context.history import chat_history
from ai_orchestrator.contracts.agent import AgentResult
from ai_orchestrator.contracts.common import Notice
from ai_orchestrator.contracts.sse_events import Answer, CitationEvent, NoticeEvent, SynthesisStarted
from ai_orchestrator.model_gateway.gateway import ModelGateway
from ai_orchestrator.model_gateway.types import ChatMessage, ModelCallMeta
from ai_orchestrator.streaming.publisher import EventPublisher


class Synthesizer:
    def __init__(self, model_gateway: ModelGateway, prompt: str, events: EventPublisher) -> None:
        self._models = model_gateway
        self._prompt = prompt
        self._events = events

    async def run(
        self,
        *,
        request_id: UUID,
        user_message: str,
        memory: MemoryContext,
        results: list[AgentResult],
        partial: bool,
        meta: ModelCallMeta,
        actions: list[dict] | None = None,
    ) -> str:

        await self._events.publish(SynthesisStarted(request_id=request_id))
        payload = {
            "userMessage": user_message,
            "partial": partial,
            "results": [result.model_dump(mode="json", by_alias=True) for result in results],
            # Outcome of the review of write actions: awaiting the user's confirmation, or withdrawn and why.
            "actions": actions or [],
        }
        messages = [
            ChatMessage("system", self._prompt),
            *chat_history(memory),
            ChatMessage("user", json.dumps(payload, ensure_ascii=False)),
        ]
        chunks: list[str] = []
        async for chunk in self._models.stream("summarizer", messages, meta):
            if chunk:
                chunks.append(chunk)
                await self._events.publish(Answer(request_id=request_id, delta=chunk))

        seen: set[str] = set()
        notices = [notice for result in results for notice in result.notices]
        for result in results:
            for citation in result.citations:
                if citation.id not in seen:
                    await self._events.publish(CitationEvent(request_id=request_id, citation=citation))
                    seen.add(citation.id)
        if partial:
            notices.append(
                Notice(kind="SCOPE_LIMITED", message="The execution budget was exhausted or some analysis is incomplete. This answer uses the available results.")
            )
        if not results:
            notices.append(
                Notice(kind="INSUFFICIENT_INFO", message="No agent analysis results were obtained; project facts could not be verified.")
            )
        emitted: set[tuple[str, str]] = set()
        for notice in notices:
            key = (notice.kind, notice.message)
            if key not in emitted:
                await self._events.publish(NoticeEvent(request_id=request_id, notice=notice))
                emitted.add(key)
        return "".join(chunks)
