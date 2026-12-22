"""Memory spec 12.1: the notes' format and content checks, normalisation, turns and rendering."""

import json
from datetime import UTC, datetime, timedelta
from pathlib import Path
from types import SimpleNamespace
from uuid import uuid4

import pytest
from jsonschema import Draft202012Validator

from ai_orchestrator.context.base import HistoryMessage
from ai_orchestrator.context.condense import CondenseFailed, Segment, condense_text, source_of, split_segments
from ai_orchestrator.context.history import fit_whiteboard, plan_fold, split_turns
from ai_orchestrator.context.notes import (
    HEADER,
    Limits,
    check_content,
    check_format,
    facts_in,
    loose,
    must_keep,
    normalize_doc,
    parse,
    render,
    render_within,
    without_removals,
)
from ai_orchestrator.context.requirements import apply_change, check_change
from ai_orchestrator.core.tokens import estimate_tokens
from ai_orchestrator.model_gateway.checked import OutputRejected
from ai_orchestrator.model_gateway.types import ModelReply

SCHEMA = json.loads(
    (Path(__file__).parents[1] / "config" / "schemas" / "memory_notes.v1.json").read_text(encoding="utf-8")
)
VALIDATOR = Draft202012Validator(SCHEMA)


def topic(title, status="IN_PROGRESS", done=(), current="", pending=()):
    return {"title": title, "status": status, "done": list(done), "current": current, "pending": list(pending)}


def notes(requirements=(), topics=(), removals=None):
    doc = {"schemaVersion": 1, "generalRequirements": list(requirements), "topics": list(topics)}
    if removals is not None:
        doc["removals"] = removals
    return doc


OLD = notes(
    ["Keep answers short"],
    [topic("Login page redesign (task #482)", done=[{"text": "Assignee changed to Alice", "evidence": "ACTION_RESULT"}],
           current="Assignee Alice, due 2026-11-25")],
)


def fmt(doc, limits=None):
    check_format(normalize_doc(doc), VALIDATOR, limits or Limits())


# ---------- layer 1: format ----------


def test_valid_notes_pass_both_layers():
    fmt(OLD)
    check_content(None, OLD, ["Assign task #482 to Alice, due Nov 25", "Keep answers short"], action_results=True)


def test_code_fence_is_stripped_and_invalid_json_rejected():
    assert parse("```json\n" + json.dumps(OLD) + "\n```") == OLD
    with pytest.raises(OutputRejected, match="not valid JSON"):
        parse('{"schemaVersion": 1,')
    with pytest.raises(OutputRejected, match="one JSON object"):
        parse("[1, 2]")


@pytest.mark.parametrize("doc, reason", [
    ({**OLD, "extra": 1}, "Additional properties"),
    (notes(topics=[topic("A", status="in_progress")]), "is not one of"),
    (notes(topics=[topic("A", status="IN PROGRESS")]), "is not one of"),
    (notes(topics=[{**topic("A"), "done": [{"text": "x", "evidence": "USER"}]}]), "is not one of"),
    ({"schemaVersion": 2, "generalRequirements": [], "topics": []}, "schemaVersion"),
    ({"schemaVersion": 1, "topics": []}, "generalRequirements"),
])
def test_schema_rejects_bad_structure(doc, reason):
    with pytest.raises(OutputRejected, match=reason):
        fmt(doc)


def test_duplicate_titles_are_rejected_after_loose_normalisation():
    with pytest.raises(OutputRejected, match="duplicates"):
        fmt(notes(topics=[topic("Q4 Budget"), topic("q4  budget")]))


def test_length_limits():
    limits = Limits(max_requirements=1, max_topics=1, max_title_chars=5, max_text_chars=10, max_tokens=10_000)
    with pytest.raises(OutputRejected) as caught:
        fmt(notes(["a", "b"], [topic("Long title", current="x" * 11), topic("B")]), limits)
    reason = caught.value.reason
    assert "generalRequirements has 2 items" in reason and "topics has 2 items" in reason
    assert "topics[0].title has 10 characters" in reason and "topics[0].current has 11 characters" in reason


def test_token_limit_and_line_breaks():
    with pytest.raises(OutputRejected, match="tokens; at most 50"):
        fmt(notes(topics=[topic(f"Topic {n}", current="words " * 10) for n in range(5)]), Limits(max_tokens=50))
    with pytest.raises(OutputRejected, match="line break"):
        fmt(notes(["first\nsecond"]))


# ---------- layer 2: content ----------


def test_requirement_removed_without_removals_entry_is_rejected():
    new = notes([], OLD["topics"])
    with pytest.raises(OutputRejected, match='generalRequirements item "Keep answers short" was removed'):
        check_content(OLD, new, [], action_results=False)
    with pytest.raises(OutputRejected):  # a removal needs a reason
        check_content(OLD, {**new, "removals": [{"kind": "requirement", "text": "Keep answers short", "reason": " "}]},
                      [], action_results=False)
    check_content(OLD, {**new, "removals": [
        {"kind": "requirement", "text": "keep answers short", "reason": "User asked for detailed answers"}]},
        ["please give detailed answers from now on"], action_results=False)


def test_topic_disappearing_needs_a_removal():
    with pytest.raises(OutputRejected, match="disappeared"):
        check_content(OLD, notes(OLD["generalRequirements"]), [], action_results=False)
    check_content(OLD, notes(OLD["generalRequirements"], removals=[
        {"kind": "topic", "text": "Login page redesign (task #482)", "reason": "Finished long ago"}]),
        [], action_results=False)


def test_invented_references_are_rejected():
    new = notes(OLD["generalRequirements"], [*OLD["topics"], topic("Bug PROJ-77 (task #900)")])
    with pytest.raises(OutputRejected) as caught:
        check_content(OLD, new, ["look at the bug"], action_results=False)
    assert '"#900"' in caught.value.reason and '"PROJ-77"' in caught.value.reason
    check_content(OLD, new, ["look at bug proj-77, it is task 900"], action_results=False)


def test_full_width_hash_counts_as_the_same_reference():
    new = notes(OLD["generalRequirements"], [*OLD["topics"], topic("Task ＃483")])
    check_content(OLD, normalize_doc(new), ["please check task 483"], action_results=False)


@pytest.mark.parametrize("source", [
    "move it to 2026-12-03", "move it to 12/3", "move it to 3/12", "move it to Dec 3", "move it to 3 December",
    "move it to December 3rd", "move it to Dec. 3", "改到12月3日",
])
def test_dates_need_support_in_any_common_form(source):
    new = notes(OLD["generalRequirements"], [OLD["topics"][0], topic("Release", current="Due 2026-12-03")])
    check_content(OLD, new, [source], action_results=False)


@pytest.mark.parametrize("source", ["move it to next week", "move it to 12/30", "it costs 212/35"])
def test_unsupported_dates_are_rejected(source):
    new = notes(OLD["generalRequirements"], [OLD["topics"][0], topic("Release", current="Due 2026-12-03")])
    with pytest.raises(OutputRejected, match='date "2026-12-03"'):
        check_content(OLD, new, [source], action_results=False)


def test_old_dates_stay_supported_by_the_old_notes():
    check_content(OLD, OLD, ["thanks"], action_results=False)


def test_action_result_evidence_needs_an_action_result():
    new = notes(OLD["generalRequirements"], [topic(
        "Login page redesign (task #482)",
        done=[*OLD["topics"][0]["done"], {"text": "Due date moved", "evidence": "ACTION_RESULT"}],
    )])
    with pytest.raises(OutputRejected, match="claims evidence ACTION_RESULT"):
        check_content(OLD, new, ["move the due date"], action_results=False)
    check_content(OLD, new, ["move the due date"], action_results=True)
    check_content(OLD, OLD, [], action_results=False)  # carried over from the old notes


# ---------- normalisation ----------


def test_normalisation_for_storage_and_comparison():
    doc = normalize_doc({"a": [" Cafe\u0301\u200b "], "b": {"c": "x\ufeff"}})
    assert doc == {"a": ["Café"], "b": {"c": "x"}}
    assert loose("＃482  “Login”") == loose('#482 "login"') == '#482 "login"'
    assert loose("ＡＢＣ") == "abc"


def test_removals_are_not_stored():
    assert "removals" not in without_removals({**OLD, "removals": []})


# ---------- rendering ----------


def test_render_format_matches_the_spec():
    doc = notes(["Keep answers short"], [
        topic("Login page redesign (task #482)", done=[
            {"text": "Assignee changed to Alice", "evidence": "ACTION_RESULT"},
            {"text": "Due date moved from 2026-11-20 to 2026-11-25", "evidence": "ACTION_RESULT"}],
            current="Assignee Alice, due 2026-11-25"),
        topic("Q4 budget", status="INCOMPLETE",
              current="User asked how much budget is left; not answered (request cancelled)",
              pending=["User may ask again"]),
    ])
    assert render(doc) == "\n".join([  # noqa: FLY002 - one line per rendered line
        HEADER,
        "General requirements:",
        "- Keep answers short",
        "Topic: Login page redesign (task #482) [IN_PROGRESS]",
        "  Done: Assignee changed to Alice; Due date moved from 2026-11-20 to 2026-11-25",
        "  Current: Assignee Alice, due 2026-11-25",
        "Topic: Q4 budget [INCOMPLETE]",
        "  Current: User asked how much budget is left; not answered (request cancelled)",
        "  Pending: User may ask again",
    ])


def test_render_within_budget_drops_earliest_done_topics_but_never_requirements():
    doc = notes(["Keep answers short"], [
        topic("Old done", status="DONE", current="x " * 40),
        topic("Open", current="y"),
        topic("Later done", status="DONE", current="z " * 40),
    ])
    full, full_tokens = render_within(doc, 10_000)
    assert "Old done" in full
    text, _ = render_within(doc, full_tokens - 1)
    assert "Old done" not in text and "Later done" in text and "Keep answers short" in text
    text, _ = render_within(doc, 1)
    assert "Keep answers short" in text and "Topic:" not in text
    assert render_within(notes(), 100) == (None, 0)


# ---------- turns ----------


def message(role, request_id, minute):
    return SimpleNamespace(id=uuid4(), role=role, request_id=request_id, content=f"{role} {minute}",
                           tokens=1, created_at=datetime(2026, 11, 15, tzinfo=UTC) + timedelta(minutes=minute))


def test_turns_cancelled_and_late_action_results():
    r1, r2, r3 = uuid4(), uuid4(), uuid4()
    rows = [
        message("USER", r1, 1), message("ASSISTANT", r1, 2),
        message("USER", r2, 3),  # cancelled: no answer
        message("USER", r3, 4), message("ACTION_RESULT", r1, 5), message("ASSISTANT", r3, 6),
    ]
    turns = split_turns(rows)
    assert [(t.request_id, [m.role for m in t.messages], t.supplement) for t in turns] == [
        (r1, ["USER", "ASSISTANT", "ACTION_RESULT"], False), (r2, ["USER"], False), (r3, ["USER", "ASSISTANT"], False),
    ]
    # Turn 1 was folded earlier; its late result arrives after the cursor and stands alone.
    late = split_turns(rows[4:5])
    assert len(late) == 1 and late[0].supplement and late[0].messages[0].role == "ACTION_RESULT"


def sized(role, request_id, minute, tokens, content=None):
    return SimpleNamespace(id=uuid4(), role=role, request_id=request_id, content=content or role.lower(),
                           tokens=tokens, created_at=datetime(2026, 11, 15, tzinfo=UTC) + timedelta(minutes=minute))


def conversation(*sizes):
    """One USER (100 tokens) + one ASSISTANT (size) per turn."""
    rows = []
    for n, size in enumerate(sizes):
        rid = uuid4()
        rows += [sized("USER", rid, 2 * n, 100), sized("ASSISTANT", rid, 2 * n + 1, size)]
    return rows


PLAN = {"trigger": 0.8, "target": 0.6, "min_recent_turns": 1, "notes_reserve": 1000}


def test_plan_fold_does_nothing_under_the_trigger():
    rows = conversation(900, 900, 900)  # 3000 tokens
    plan = plan_fold(rows, 0, 10_000, **PLAN)
    assert plan.batch == [] and plan.total_tokens == 3000 and plan.trigger_tokens == 8000


def test_plan_fold_takes_whole_turns_until_under_the_target_with_room_for_the_notes():
    rows = conversation(1900, 1900, 1900, 1900, 1900)  # 2000 per turn, 10000 in all
    plan = plan_fold(rows, 0, 10_000, **PLAN)
    # 10000 > 8000: raw must end at most 6000 - 1000 (room for the new notes) -> the three oldest turns
    assert plan.batch == rows[:6] and plan.batch_tokens == 6000 and plan.target_tokens == 6000


def test_plan_fold_takes_the_next_whole_turn_when_one_is_not_enough():
    # 5000 + 7000 + 4000 + 9000 = 25000 of a 30000 budget: over 24000, must end at most 18000 - 3000
    rows = conversation(4900, 6900, 3900, 8900)
    plan = plan_fold(rows, 0, 30_000, trigger=0.8, target=0.6, min_recent_turns=1, notes_reserve=3000)
    assert plan.batch == rows[:4] and plan.batch_tokens == 12000  # turns 1 and 2 whole, not part of turn 2
    assert plan.total_tokens - plan.batch_tokens + 3000 <= 18000  # under 60% even with full-size notes


def test_plan_fold_counts_the_notes_and_keeps_the_last_turn():
    rows = conversation(400, 9000)
    plan = plan_fold(rows, 500, 10_000, **PLAN)  # 500 + 500 + 9100 = 10100
    assert plan.batch == rows[:2]  # the last turn never folds, however large
    assert plan_fold(conversation(9500), 0, 10_000, **PLAN).batch == []


def test_plan_fold_never_splits_a_turn_and_folds_late_results_as_a_prefix():
    rows = conversation(1900, 1900, 1900, 1900, 1900)
    late = sized("ACTION_RESULT", rows[0].request_id, 100, 50)
    plan = plan_fold([late, *rows], 0, 10_000, **PLAN)
    assert plan.batch[0] is late and plan.batch[-1].role == "ASSISTANT"
    assert all(m.role in ("USER", "ASSISTANT", "ACTION_RESULT") for m in plan.batch)


def turn(question, *answers):
    return [HistoryMessage("user", "q", question), *(HistoryMessage("assistant", "a" * 400, n) for n in answers)]


def test_whiteboard_keeps_everything_under_the_hard_limit_and_drops_whole_old_turns_over_it():
    history = turn(100, 900) + turn(100, 900) + turn(100, 5000)
    kept, dropped = fit_whiteboard(history, 10_000, 1)
    assert kept == history and dropped == 0  # 7100 is over a 4000 budget but under the hard limit: all kept
    kept, dropped = fit_whiteboard(history, 6500, 1)
    assert kept == history[2:] and dropped == 2  # oldest whole turn dropped, latest turn complete


def test_whiteboard_never_cuts_a_message_even_past_the_hard_limit():
    history = turn(100, 900) + turn(100, 20_000)
    kept, dropped = fit_whiteboard(history, 8000, 1)
    assert kept == history[2:] and dropped == 2  # the older turn is left out, the latest stays whole
    assert all("omitted" not in m.content for m in kept)


# ---------- splitting over-long messages ----------


def test_split_json_arrays_by_item_and_never_inside_one():
    items = [{"title": f"Task {n}", "due": "2026-11-20", "note": "x" * 120} for n in range(40)]
    segments = split_segments(json.dumps(items), 400, 50)
    assert len(segments) > 1
    for segment in segments:
        assert estimate_tokens(segment.text) <= 400
        for line in segment.text.split("\n"):
            json.loads(line)  # every line is one whole item
    assert sum(len(seg.text.split("\n")) for seg in segments) == 40


def test_split_text_by_paragraph_then_sentence_and_keeps_order():
    paragraphs = [f"Section {n}. " + "Task #" + str(100 + n) + " is due 2026-11-2" + str(n % 9) + ". " + "word " * 150
                  for n in range(6)]
    text = "\n\n".join(paragraphs)
    segments = split_segments(text, 300, 40)
    assert all(estimate_tokens(seg.text) <= 300 for seg in segments)
    assert "".join(seg.text for seg in segments).replace("\n", "") == text.replace("\n", "")
    assert segments[0].context == "" and segments[1].context and segments[1].context in segments[0].text


def test_hard_split_backs_off_to_whitespace_so_ids_stay_whole():
    text = " ".join(f"LT-{n}" for n in range(1000, 1600))
    segments = split_segments(text, 200, 0)
    pieces = [token for seg in segments for token in seg.text.split()]
    assert pieces == text.split()  # no ID was cut in two


def test_ids_and_dates_next_to_chinese_text_are_facts():
    """\\b saw no boundary between CJK characters and an ID, so these were never protected."""
    assert facts_in("任务LT-123456，截止2026-11-20前，见#482") == ["#482", "LT-123456", "2026-11-20"]
    assert facts_in("aLT-1 and LT-12a are not IDs; 12026-11-20 is not a date") == []


def test_hard_split_without_spaces_never_cuts_an_id_or_a_date():
    """Audit M02: Chinese has no whitespace to back off to."""
    text = "甲" * 31 + "LT-123456" + "乙" * 40 + "2026-11-20" + "丙" * 40
    segments = split_segments(text, 32, 0)
    assert len(segments) > 1 and "".join(seg.text for seg in segments) == text
    assert sum("LT-123456" in seg.text for seg in segments) == 1
    assert sum("2026-11-20" in seg.text for seg in segments) == 1
    item = json.dumps([{"note": text}], ensure_ascii=False)  # one JSON item too big for a section
    assert sum("LT-123456" in seg.text for seg in split_segments(item, 32, 0)) == 1


async def test_a_fact_the_split_broke_fails_the_whole_message(monkeypatch):
    """Last line of defence: every section passes its own check, but the message lost LT-123456."""
    import ai_orchestrator.context.condense as condense_module

    broken = [Segment("见 LT-12", ""), Segment("3456 的进度", "")]
    monkeypatch.setattr(condense_module, "split_segments", lambda *args: broken)
    with pytest.raises(CondenseFailed, match="LT-123456"):
        await condense_text(SectionModel(), "memory", "Condense.", SimpleNamespace(request_id=None, agent_id=None),
                            "见 LT-123456 的进度", source_of("USER"), segment_tokens=300, overlap_tokens=0,
                            summary_tokens=80, parallel=2, repairs=0)


# ---------- standing requirements ----------


def test_requirement_quote_must_be_copied_from_the_user_message():
    message = "Thanks. From now on keep your answers short, please."
    change = check_change({"add": [{"text": "Keep answers short", "quote": "from now on keep your answers short"}],
                           "remove": []}, message, [], Limits())
    assert change.add == [("Keep answers short", "from now on keep your answers short")]
    with pytest.raises(OutputRejected, match="not copied exactly"):
        check_change({"add": [{"text": "Keep answers short", "quote": "always be brief"}]}, message, [], Limits())


def test_requirement_removal_must_name_an_existing_one_with_a_reason():
    current = ["Keep answers short"]
    message = "You can give detailed answers now."
    with pytest.raises(OutputRejected, match="not one of currentRequirements"):
        check_change({"remove": [{"text": "Answer in French", "reason": "changed"}]}, message, current, Limits())
    with pytest.raises(OutputRejected, match="needs a reason"):
        check_change({"remove": [{"text": "Keep answers short", "reason": ""}]}, message, current, Limits())
    change = check_change({"remove": [{"text": "keep answers short", "reason": "user wants detail"}],
                           "add": [{"text": "Give detailed answers", "quote": "give detailed answers now"}]},
                          message, current, Limits())
    assert apply_change(notes(current), change)["generalRequirements"] == ["Give detailed answers"]


def test_existing_requirement_is_not_added_twice():
    message = "From now on keep answers short."
    change = check_change({"add": [{"text": "Keep answers short", "quote": "keep answers short"}]},
                          message, ["Keep answers short"], Limits())
    assert change.empty


def test_removing_one_requirement_twice_frees_only_one_slot():
    """Audit M01: the limit is checked on the list that will be stored, not on len(remove)."""
    limits = Limits()
    current = [f"Rule {number}" for number in range(limits.max_requirements)]
    message = "Drop rule 0. Add use metric units and add cite sources."
    value = {
        "remove": [{"text": "Rule 0", "reason": "user dropped it"}, {"text": "rule 0", "reason": "again"}],
        "add": [{"text": "Use metric units", "quote": "use metric units"},
                {"text": "Cite sources", "quote": "cite sources"}],
    }
    with pytest.raises(OutputRejected, match=f"at most {limits.max_requirements}"):
        check_change(value, message, current, limits)
    value["add"] = value["add"][:1]
    change = check_change(value, message, current, limits)
    assert len(change.remove) == 1
    assert len(apply_change(notes(current), change)["generalRequirements"]) == limits.max_requirements


def test_same_requirement_added_twice_in_one_change_is_stored_once():
    message = "From now on use metric units. Really, use metric units."
    change = check_change({"add": [{"text": "Use metric units", "quote": "use metric units"},
                                   {"text": "use  metric units", "quote": "use metric units"}]},
                          message, [], Limits())
    assert apply_change(None, change)["generalRequirements"] == ["Use metric units"]


# ---------- must keep ----------


def test_must_keep_takes_action_result_and_user_facts_and_old_done_ids():
    batch = [
        SimpleNamespace(role="USER", content="Move #482 to 2026-11-25 and look at OPS-12"),
        SimpleNamespace(role="ASSISTANT", content="Done. Also #999 is related."),
        SimpleNamespace(role="ACTION_RESULT", content="Created task #495"),
    ]
    old = notes(topics=[topic("Old", done=[{"text": "Closed #300", "evidence": "ACTION_RESULT"}])])
    assert must_keep(batch, old) == ["#482", "OPS-12", "2026-11-25", "#495", "#300"]


def test_missing_must_keep_fact_is_rejected_and_named():
    new = notes(["Keep answers short"], [topic("Login page redesign (task #482)",
                done=[{"text": "Assignee changed to Alice", "evidence": "ACTION_RESULT"}])])
    with pytest.raises(OutputRejected, match='"#495" from the new turns is missing'):
        check_content(OLD, normalize_doc(new), ["Created task #495"], action_results=True, keep=["#495"])
    new["topics"].append(topic("Task #495", done=[{"text": "Created task #495", "evidence": "ACTION_RESULT"}]))
    check_content(OLD, normalize_doc(new), ["Created task #495"], action_results=True, keep=["#495"])


def test_done_item_cannot_vanish_quietly():
    new = notes(["Keep answers short"], [topic("Login page redesign (task #482)", current="Assignee Alice")])
    with pytest.raises(OutputRejected, match='done item "Assignee changed to Alice" was removed'):
        check_content(OLD, normalize_doc(new), [], action_results=False)
    new["removals"] = [{"kind": "done", "text": "Assignee changed to Alice", "reason": "superseded"}]
    check_content(OLD, normalize_doc(new), [], action_results=False)


def test_done_items_may_merge_when_their_ids_stay():
    old = notes(topics=[topic("Sprint", done=[{"text": "Closed #300", "evidence": "ACTION_RESULT"},
                                              {"text": "Closed #301", "evidence": "ACTION_RESULT"}])])
    new = notes(topics=[topic("Sprint", done=[{"text": "Closed #300 and #301", "evidence": "ACTION_RESULT"}])])
    check_content(old, normalize_doc(new), [], action_results=False)


# ---------- condensing sections ----------


class SectionModel:
    """Replies per call number; the default reply keeps every mustKeep fact."""

    def __init__(self, replies=None):
        self.calls, self.replies = [], replies or {}

    async def complete(self, role, messages, meta, *, tools=None, json_output=False):
        self.calls.append(messages)
        payload = json.loads(messages[1].content)
        reply = self.replies.get(len(self.calls))
        if reply is None:
            reply = json.dumps({"summary": f"Part {payload['section']}: " + " ".join(payload["mustKeep"])})
        return ModelReply("fake", reply)

    async def reject(self, reply, reason):
        pass


def long_answer():
    return "\n\n".join(f"Task #{100 + n} {'blocked ' * 60}due 2026-11-{10 + n}." for n in range(6))


async def condense(model, **changes):
    options = {"segment_tokens": 300, "overlap_tokens": 30, "summary_tokens": 80, "parallel": 2, "repairs": 1}
    return await condense_text(model, "memory", "Condense.", SimpleNamespace(request_id=None, agent_id=None),
                               long_answer(), source_of("ASSISTANT"), **{**options, **changes})


async def test_condensed_sections_keep_their_ids_and_dates_in_order():
    result = await condense(SectionModel())
    lines = result.content.split("\n")
    assert lines[0].startswith("This message was too long") and result.segments == len(lines) - 1 > 1
    assert [line.split("]")[0] for line in lines[1:]] == [f"[Section {k}/{result.segments}" for k in
                                                          range(1, result.segments + 1)]
    for n in range(6):
        assert f"#{100 + n}" in result.content and f"2026-11-{10 + n}" in result.content


async def test_a_section_missing_a_fact_is_repaired_and_an_empty_one_fails():
    model = SectionModel(replies={1: json.dumps({"summary": "Some tasks are blocked."})})
    result = await condense(model)
    assert "#100" in result.content
    assert 'is missing "#100"' in model.calls[1][-1].content  # the repair names what was left out
    with pytest.raises(CondenseFailed):
        await condense(SectionModel(replies={1: json.dumps({"summary": " "}), 2: json.dumps({"summary": ""})}))
