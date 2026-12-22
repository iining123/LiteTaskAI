"""Request state machine (design doc 4.2): the route a request may take, like a production routing.

The table only states which moves are legal. RequestsRepository.transition() is the single place that
changes a request's state: it checks the move against the state stored in the database (so two
instances cannot both move the same request), and records every move in ai_request_transitions.
Orchestrator.move_to() wraps it and runs the side effects that belong to the target state.

Requests are persisted from ADMITTED on. A request rejected during admission (no access, too many
running, billing denied) never gets a row; the rejection is the HTTP error itself. Usage reporting
is not a state; it happens after a terminal state is reached.
"""

from enum import StrEnum


class RequestState(StrEnum):
    ADMITTED = "ADMITTED"
    RUNNING = "RUNNING"
    SYNTHESIZING = "SYNTHESIZING"
    COMPLETED = "COMPLETED"
    FAILED = "FAILED"
    CANCELLED = "CANCELLED"


S = RequestState

TRANSITIONS: dict[RequestState, frozenset[RequestState]] = {
    S.ADMITTED: frozenset({S.RUNNING, S.FAILED, S.CANCELLED}),
    # An exhausted budget is not a separate state: dispatch stops and the request moves to
    # SYNTHESIZING, with the final result marked PARTIAL.
    S.RUNNING: frozenset({S.SYNTHESIZING, S.FAILED, S.CANCELLED}),
    S.SYNTHESIZING: frozenset({S.COMPLETED, S.FAILED, S.CANCELLED}),
    S.COMPLETED: frozenset(),
    S.FAILED: frozenset(),
    S.CANCELLED: frozenset(),
}

TERMINAL: frozenset[RequestState] = frozenset(state for state, targets in TRANSITIONS.items() if not targets)

# Entering these states releases the billing reservation.
RELEASE_ON: frozenset[RequestState] = frozenset({S.FAILED, S.CANCELLED})

# States whose owner keeps a heartbeat; the stale-request sweeper fails them when it stops.
LEASED: frozenset[RequestState] = frozenset({S.RUNNING, S.SYNTHESIZING})


def sources(target: RequestState) -> frozenset[RequestState]:
    """States from which target may be entered."""
    return frozenset(state for state, targets in TRANSITIONS.items() if target in targets)
