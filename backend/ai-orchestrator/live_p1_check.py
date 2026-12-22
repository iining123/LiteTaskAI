import asyncio
import json
import os
import re
from dataclasses import asdict
from pathlib import Path
from uuid import uuid4

from ai_orchestrator.contracts.agent import AgentResult
from ai_orchestrator.contracts.common import Citation
from ai_orchestrator.core.config_loader import load_config
from ai_orchestrator.model_gateway.types import ModelCallMeta, ModelReply
from ai_orchestrator.orchestration.intent import IntentClassifier
from ai_orchestrator.orchestration.planners.base import PlannerState
from ai_orchestrator.orchestration.planners.llm_planner import LlmPlanner
from ai_orchestrator.orchestration.synthesis import Synthesizer
from ai_orchestrator.plugins import load_plugins


class LiveTestGateway:
    def __init__(self, report):
        self.report = report

    async def complete(self, role, messages, meta, json_output=False):
        import litellm

        response = await litellm.acompletion(
            model=os.environ.get("P1_TEST_MODEL", "deepseek/deepseek-chat"),
            messages=[{"role": m.role, "content": m.content} for m in messages],
            temperature=0.2, max_tokens=900, timeout=45, num_retries=0,
            extra_body={"thinking": {"type": "disabled"}},
            response_format={"type": "json_object"} if json_output else None,
        )
        content = response.choices[0].message.content
        self.report["calls"].append({"role": role, "output": content,
                                     "usage": response.usage.model_dump()})
        return ModelReply(model=response.model, content=content)

    async def stream(self, role, messages, meta):
        import litellm

        response = await litellm.acompletion(
            model=os.environ.get("P1_TEST_MODEL", "deepseek/deepseek-chat"),
            messages=[{"role": m.role, "content": m.content} for m in messages],
            temperature=0.2, max_tokens=900, timeout=45, num_retries=0,
            extra_body={"thinking": {"type": "disabled"}},
            stream=True, stream_options={"include_usage": True},
        )
        record = {"role": role, "output": "", "usage": None, "chunks": 0}
        self.report["calls"].append(record)
        async for chunk in response:
            if getattr(chunk, "usage", None):
                record["usage"] = chunk.usage.model_dump()
            if chunk.choices and chunk.choices[0].delta.content:
                text = chunk.choices[0].delta.content
                record["output"] += text
                record["chunks"] += 1
                yield text


class Events:
    def __init__(self):
        self.rows = []

    async def publish(self, event):
        self.rows.append({"event": event.event, **event.model_dump(mode="json", by_alias=True)})


async def main():
    load_plugins()
    config = load_config(Path(__file__).parent / "config")
    report = {"scope": "Real P1 logic and prompts; test-only model adapter; synthetic Agent results",
              "calls": [], "checks": []}
    model = LiveTestGateway(report)
    meta = ModelCallMeta(uuid4(), uuid4(), uuid4(), uuid4())
    intent = IntentClassifier(model, config.prompts[config.runtime.prompts.intent]
        + "\nMode descriptions:\n" + "\n".join(f"{m.id}: {m.description}" for m in config.modes.values()),
        list(config.modes))
    try:
        for message, expected in [
            ("Hello, what can you help me with?", "CHAT"),
            ("Analyze project delay risks and recommend mitigations", "RISK_ANALYSIS"),
            ("Break implementing login into draft development tasks", "TASK_BREAKDOWN"),
        ]:
            actual = await intent.classify(message, [], meta)
            raw = report["calls"][-1]["output"]
            report["checks"].append({"test": "intent", "input": message,
                "expected": expected, "actual": actual,
                "passed": actual == expected and (raw or "").strip() == expected})
        planner = LlmPlanner(model, config.prompts[config.runtime.prompts.planner])
        result = AgentResult(request_id=meta.request_id, agent_run_id=uuid4(), agent_id="risk",
            status="SUCCEEDED", output={"summary": "Synthetic task T1 is two days overdue and needs a draft remediation task"},
            citations=[Citation(id="T1", kind="TASK", ref_id="T1", title="Synthetic task", link="/tasks/T1")])
        state = PlannerState("RISK_ANALYSIS", "Draft remediation tasks based on the existing risk analysis", [],
            [config.agents["planning"]], [result], 4000, 2, 1)
        decision = await planner.decide(state, meta)
        report["checks"].append({"test": "planner_dependency", "decision": asdict(decision),
            "passed": not decision.finish and len(decision.dispatch) == 1
            and decision.dispatch[0].agent_id == "planning"
            and result.agent_run_id in decision.dispatch[0].use_results_of})
        events = Events()
        answer = await Synthesizer(model, config.prompts[config.runtime.prompts.synthesis], events).run(
            request_id=meta.request_id, user_message="Summarize the risks in Chinese. Do not create tasks.", history=[],
            results=[result], partial=True, meta=meta)
        report["checks"].append({"test": "synthesis_stream", "passed": bool(answer.strip())
            and any(e["event"] == "answer" for e in events.rows),
            "semantic_review": "Manually verify T1 citation, partial-results caveat and no claimed writes"})
        report["checks"].append({"test": "no_internal_partial_field", "passed":
            re.search(r"\bpartial\b", answer, re.IGNORECASE) is None})
        report["events"] = events.rows
    except Exception as exc:
        report["error_type"] = type(exc).__name__
        raise SystemExit("Live check failed: " + type(exc).__name__) from None
    finally:
        Path("live_p1_report.json").write_text(json.dumps(report, ensure_ascii=False, indent=2, default=str), encoding="utf-8")
    print("Live checks complete; inspect live_p1_report.json for assertions and semantic review.")


if __name__ == "__main__":
    asyncio.run(main())
