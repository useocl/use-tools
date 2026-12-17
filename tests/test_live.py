"""Black-box test of J04 live resources and subscriptions, over real MCP stdio.

The server under test is launched by :mod:`serverproc` from ``USE_MCP_CMD`` (the
Java server for J04; the Python server does not implement these resources). The
test relies only on the public MCP contract: resource reads, ``resources/subscribe``
/ ``resources/unsubscribe``, and ``notifications/resources/updated`` surfaced
through a :class:`ClientSession` ``message_handler``.

Hand-computed expectations (tests/fixtures/smoke.use):

    model Smoke
    class Item
      attributes n : Integer
    constraints
      context Item inv nonNeg: self.n >= 0

Invariant status for ``use://invariants`` as the smoke sequence runs (each step a
separate ``use_run_soil`` call), subscribing *after* load so the load-time change
(empty -> satisfied) is not counted:

  * start (after load, empty population): nonNeg satisfied (vacuous forall)
  * !new Item('a'): n unset -> nonNeg VIOLATED, offender 'a'   (change 1)
  * !a.n := 5:      nonNeg SATISFIED                           (change 2)
  * !a.n := -1:     nonNeg VIOLATED, offender 'a'              (change 3)
  * !a.n := 7:      nonNeg SATISFIED                           (change 4)

So a client subscribed to ``use://invariants`` receives exactly four
``resources/updated`` notifications for that URI, in that order.

A no-op assignment ``!a.n := 7`` when n is already 7 leaves the invariant
document byte-identical, so it produces no ``use://invariants`` notification.
``use://state`` changes on every assignment. Unsubscribe stops notifications. Two
subscribed clients both receive them. A client that never subscribes receives no
resource notifications. Reading a resource before load returns an empty document.
"""
from __future__ import annotations

import json
import warnings
from contextlib import asynccontextmanager
from pathlib import Path

import anyio
import pytest

from mcp import ClientSession, ResourceUpdatedNotification
from mcp.client.stdio import stdio_client
from mcp.shared.exceptions import MCPDeprecationWarning

from serverproc import server_parameters

pytestmark = pytest.mark.real_use

REPO_ROOT = Path(__file__).resolve().parents[1]
FIXTURE = REPO_ROOT / "tests" / "fixtures" / "smoke.use"

STATE_URI = "use://state"
INVARIANTS_URI = "use://invariants"
EVENTS_URI = "use://events"

# Grace period for an async resources/updated notification to be dispatched to
# the message_handler after the triggering tool call returns.
SETTLE = 0.3


class Collector:
    """Records the URIs of resources/updated notifications the session surfaces."""

    def __init__(self) -> None:
        self.updated: list[str] = []

    async def __call__(self, message) -> None:
        # message is a ServerNotification (or a transport Exception we ignore).
        if isinstance(message, ResourceUpdatedNotification):
            self.updated.append(message.params.uri)

    def count(self, uri: str) -> int:
        return sum(1 for u in self.updated if u == uri)


@asynccontextmanager
async def live_session(collector: Collector | None = None):
    """A ClientSession wired with a message_handler that collects notifications."""
    params = server_parameters()
    handler = collector if collector is not None else Collector()
    async with stdio_client(params) as (read, write):
        async with ClientSession(read, write, message_handler=handler) as session:
            await session.initialize()
            yield session


def _subscribe(session, uri):
    # resources/subscribe is deprecated on the client (removed in the 2026-07-28
    # protocol) but functional against the 2025-era Java SDK server, which is the
    # version negotiated here. Silence the expected deprecation warning.
    with warnings.catch_warnings():
        warnings.simplefilter("ignore", MCPDeprecationWarning)
        return session.subscribe_resource(uri)


def _unsubscribe(session, uri):
    with warnings.catch_warnings():
        warnings.simplefilter("ignore", MCPDeprecationWarning)
        return session.unsubscribe_resource(uri)


def _text(result) -> str:
    """The text of the first resource-content block of a read_resource result."""
    return result.contents[0].text


async def _run(session, script: str):
    return await session.call_tool("use_run_soil", {"script": script})


# ---- reads before load are empty documents -----------------------------------


def test_reading_resources_before_load_returns_empty_documents():
    async def run():
        async with live_session() as session:
            state = json.loads(_text(await session.read_resource(STATE_URI)))
            invs = json.loads(_text(await session.read_resource(INVARIANTS_URI)))
            events = json.loads(_text(await session.read_resource(EVENTS_URI)))
            return state, invs, events

    state, invs, events = anyio.run(run)
    # A clear empty document, not an error.
    assert state["loaded"] is False
    assert state["objects"] == []
    assert invs["loaded"] is False
    assert invs["invariants"] == []
    assert events["loaded"] is False
    assert events["events"] == []


# ---- exactly four invariant updates in order ----------------------------------


def test_invariants_subscription_receives_four_ordered_updates():
    async def run():
        collector = Collector()
        async with live_session(collector) as session:
            # Load first, THEN subscribe, so the load-time change
            # (empty -> satisfied) is not counted against our four.
            await session.call_tool("use_load_model", {"path": str(FIXTURE)})
            await _subscribe(session, INVARIANTS_URI)

            # Read the baseline: nonNeg satisfied on the empty population.
            base = json.loads(_text(await session.read_resource(INVARIANTS_URI)))
            statuses = [base["invariants"][0]["status"]]

            for stmt in ("!new Item('a')", "!a.n := 5", "!a.n := -1", "!a.n := 7"):
                await _run(session, stmt)
                await anyio.sleep(SETTLE)
                doc = json.loads(_text(await session.read_resource(INVARIANTS_URI)))
                statuses.append(doc["invariants"][0]["status"])

            # Let the last notification settle.
            await anyio.sleep(SETTLE)
            return collector.updated[:], statuses

    updated, statuses = anyio.run(run)

    # Exactly four updates, all for the invariants URI, in order.
    inv_updates = [u for u in updated if u == INVARIANTS_URI]
    assert len(inv_updates) == 4, f"expected 4 invariants updates, got {updated}"
    # Hand-computed status after each read.
    assert statuses == ["satisfied", "violated", "satisfied", "violated", "satisfied"], statuses


# ---- a no-op assignment sends no invariants notification ----------------------


def test_noop_assignment_sends_no_invariants_notification():
    async def run():
        collector = Collector()
        async with live_session(collector) as session:
            await session.call_tool("use_load_model", {"path": str(FIXTURE)})
            # Put 'a' at n = 7 (satisfied) BEFORE subscribing, so the setup does
            # not count.
            await _run(session, "!new Item('a')\n!a.n := 7")
            await _subscribe(session, INVARIANTS_URI)
            await anyio.sleep(SETTLE)
            before = collector.count(INVARIANTS_URI)

            # Re-assign the SAME value 7: nonNeg stays satisfied and the invariant
            # document is byte-identical -> no invariants/updated notification.
            # (Justification: nothing observable changed for this resource.)
            await _run(session, "!a.n := 7")
            await anyio.sleep(SETTLE)
            after_noop = collector.count(INVARIANTS_URI)

            # A real change (n := -2) must still notify, proving the subscription
            # is live and the no-op silence was not a dead subscription.
            await _run(session, "!a.n := -2")
            await anyio.sleep(SETTLE)
            after_change = collector.count(INVARIANTS_URI)
            return before, after_noop, after_change

    before, after_noop, after_change = anyio.run(run)
    assert after_noop == before, "a no-op assignment must send no invariants notification"
    assert after_change == before + 1, "a real change must send exactly one notification"


# ---- state changes on every assignment ----------------------------------------


def test_state_resource_changes_on_every_assignment():
    async def run():
        collector = Collector()
        async with live_session(collector) as session:
            await session.call_tool("use_load_model", {"path": str(FIXTURE)})
            await _subscribe(session, STATE_URI)
            await anyio.sleep(SETTLE)

            for stmt in ("!new Item('a')", "!a.n := 5", "!a.n := -1", "!a.n := 7"):
                await _run(session, stmt)
                await anyio.sleep(SETTLE)
            await anyio.sleep(SETTLE)
            return collector.count(STATE_URI)

    # Four state-changing statements -> four state updates (create + three
    # distinct assignments; each changes the state hash).
    assert anyio.run(run) == 4


# ---- unsubscribe stops notifications ------------------------------------------


def test_unsubscribe_stops_notifications():
    async def run():
        collector = Collector()
        async with live_session(collector) as session:
            await session.call_tool("use_load_model", {"path": str(FIXTURE)})
            await _subscribe(session, INVARIANTS_URI)
            await _run(session, "!new Item('a')")  # satisfied -> violated
            await anyio.sleep(SETTLE)
            while_subscribed = collector.count(INVARIANTS_URI)

            await _unsubscribe(session, INVARIANTS_URI)
            await anyio.sleep(SETTLE)
            # Changes after unsubscribe must not be delivered.
            await _run(session, "!a.n := 5")   # violated -> satisfied
            await _run(session, "!a.n := -1")  # satisfied -> violated
            await anyio.sleep(SETTLE)
            after_unsubscribe = collector.count(INVARIANTS_URI)
            return while_subscribed, after_unsubscribe

    while_subscribed, after_unsubscribe = anyio.run(run)
    assert while_subscribed >= 1, "should receive at least one update while subscribed"
    assert after_unsubscribe == while_subscribed, "unsubscribe must stop notifications"


# ---- a client that never subscribes receives nothing --------------------------


def test_client_that_never_subscribes_receives_no_resource_notifications():
    async def run():
        collector = Collector()
        async with live_session(collector) as session:
            await session.call_tool("use_load_model", {"path": str(FIXTURE)})
            # No subscribe. Drive several state changes.
            await _run(session, "!new Item('a')\n!a.n := 5\n!a.n := -1")
            await anyio.sleep(SETTLE)
            return collector.updated[:]

    assert anyio.run(run) == [], "no subscription -> no resource notifications"


# ---- two subscribed clients both receive --------------------------------------


def test_two_clients_both_receive_invariants_updates():
    async def run():
        c1 = Collector()
        c2 = Collector()
        async with live_session(c1) as s1, live_session(c2) as s2:
            # Each client drives its own in-process USE session (the server is
            # per-stdio-connection), so load and subscribe on both, then change
            # state on both and confirm each sees its own notification.
            await s1.call_tool("use_load_model", {"path": str(FIXTURE)})
            await s2.call_tool("use_load_model", {"path": str(FIXTURE)})
            await _subscribe(s1, INVARIANTS_URI)
            await _subscribe(s2, INVARIANTS_URI)
            await anyio.sleep(SETTLE)
            await _run(s1, "!new Item('a')")
            await _run(s2, "!new Item('b')")
            await anyio.sleep(SETTLE)
            return c1.count(INVARIANTS_URI), c2.count(INVARIANTS_URI)

    n1, n2 = anyio.run(run)
    assert n1 >= 1, "client 1 should receive its invariants update"
    assert n2 >= 1, "client 2 should receive its invariants update"
