"""Black-box MCP test of protocol state machine support (SM2), over real stdio.

The server under test is launched by :mod:`serverproc` from ``USE_MCP_CMD`` (the
Java server for SM2; the Python reference server does not implement these). The
test relies only on the public MCP contract: tool results, resource reads, and
``resources/subscribe`` / ``notifications/resources/updated`` surfaced through a
:class:`ClientSession` ``message_handler``.

Hand-computed expectations:

flight-psm.use (class Flight, psm Lifecycle):
  states start(initial), planned, boarding, airborne, landed(final);
  transitions start->planned(create), planned->boarding(board),
  boarding->airborne(depart), airborne->landed(land).
  * describe -> one machine Lifecycle, 5 states, 4 transitions.
  * !new Flight('f') -> state planned; board/depart/land -> boarding/airborne/
    landed; a `transition` event lies between operation_entered and
    operation_exited of each driving operation.
  * depart() before board() -> refused (ok false), state unchanged, no new
    transition event.

stateinv-psm.use (class T, psm P: zero[x=0] -> one[x=1] {set5()}):
  * set5() assigns 5, so the target invariant x=1 is false -> refused with
    "Target state invariant result: false" in the run result; x stays 0, state
    stays zero.

dispenser-psm.use (class Dispenser, psm Usage):
  * !new Dispenser('d'); accept(10) -> hasCoins (amount 10); accept(100) ->
    enoughCoins (amount 110). Then !d.amount := 5 (direct write): state stays
    enoughCoins but its invariant amount>=100 is now false.
  * use_check (default) -> ok True (USE ignores state invariants), with
    state_invariants listing enoughCoins violated.
  * use_check include_state_invariants=True -> ok False, failures +1, a failed
    entry with kind state_invariant.
  * subscribing to use://invariants then the direct write above produces one
    notification and the document shows the violated state invariant.

smoke.use (no state machine): the direct writes produce no state_invariants
entries and the state_invariants list stays empty.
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

from serverproc import client_session, error_text, is_error, server_parameters, structured

pytestmark = pytest.mark.real_use

REPO_ROOT = Path(__file__).resolve().parents[1]
FLIGHT = REPO_ROOT / "tests" / "fixtures" / "flight-psm.use"
DISPENSER = REPO_ROOT / "tests" / "fixtures" / "dispenser-psm.use"
STATEINV = REPO_ROOT / "tests" / "fixtures" / "stateinv-psm.use"
SMOKE = REPO_ROOT / "tests" / "fixtures" / "smoke.use"

INVARIANTS_URI = "use://invariants"
STATE_URI = "use://state"
EVENTS_URI = "use://events"

SETTLE = 0.3


# ---- describe -----------------------------------------------------------------


def test_describe_flight_reports_machine_states_transitions():
    async def run():
        async with client_session() as session:
            await session.call_tool("use_load_model", {"path": str(FLIGHT)})
            d = await session.call_tool("use_describe_model", {"classes": ["Flight"]})
            return structured(d)

    sc = anyio.run(run)
    flight = sc["classes"]["Flight"]
    sms = flight["statemachines"]
    assert len(sms) == 1, sms
    sm = sms[0]
    assert sm["name"] == "Lifecycle"
    assert sm["kind"] == "protocol"

    states = {s["name"]: s for s in sm["states"]}
    assert len(states) == 5, states
    assert states["start"]["type"] == "initial"
    assert states["planned"]["type"] == "normal"
    assert states["boarding"]["type"] == "normal"
    assert states["airborne"]["type"] == "normal"
    assert states["landed"]["type"] == "final"

    trans = {(t["from"], t["to"]): t for t in sm["transitions"]}
    assert len(trans) == 4, trans
    assert trans[("start", "planned")]["trigger"] == "create"
    assert trans[("planned", "boarding")]["trigger"] == "board"
    assert trans[("boarding", "airborne")]["trigger"] == "depart"
    assert trans[("airborne", "landed")]["trigger"] == "land"


def test_class_without_machine_has_empty_statemachines_and_states():
    async def run():
        async with client_session() as session:
            await session.call_tool("use_load_model", {"path": str(SMOKE)})
            d = structured(await session.call_tool("use_describe_model", {}))
            await session.call_tool("use_run_soil", {"script": "!new Item('a')"})
            st = structured(await session.call_tool("use_get_state", {}))
            return d, st

    d, st = anyio.run(run)
    assert d["classes"]["Item"]["statemachines"] == []
    obj = next(o for o in st["objects"] if o["name"] == "a")
    assert obj["states"] == []


# ---- legal sequence: state advances, transition events in order ---------------


def _state_of(obj):
    states = obj["states"]
    assert len(states) == 1, states
    return states[0]["state"]


def _cur_state(state_doc, name="f"):
    obj = next(o for o in state_doc["objects"] if o["name"] == name)
    return _state_of(obj)


def test_legal_sequence_advances_state_and_logs_transition_events():
    async def run():
        async with client_session() as session:
            await session.call_tool("use_load_model", {"path": str(FLIGHT)})
            seen = []
            await session.call_tool("use_run_soil", {"script": "!new Flight('f')"})
            seen.append(_cur_state(structured(await session.call_tool("use_get_state", {}))))
            for stmt in ("!f.board()", "!f.depart()", "!f.land()"):
                await session.call_tool("use_run_soil", {"script": stmt})
                seen.append(_cur_state(structured(await session.call_tool("use_get_state", {}))))
            ev = json.loads((await session.read_resource(EVENTS_URI)).contents[0].text)
            return seen, ev

    seen, ev = anyio.run(run)
    assert seen == ["planned", "boarding", "airborne", "landed"], seen

    events = ev["events"]
    # Each driving operation records operation_entered, transition, operation_exited
    # in that order; assert the transition lies between the op's entry and exit.
    _assert_transition_between(events, "board", "planned", "boarding")
    _assert_transition_between(events, "depart", "boarding", "airborne")
    _assert_transition_between(events, "land", "airborne", "landed")


def _assert_transition_between(events, op, source, target):
    enter = exit_ = trans = -1
    for i, e in enumerate(events):
        if e["kind"] == "operation_entered" and e["detail"] == op and enter < 0:
            enter = i
        elif e["kind"] == "operation_exited" and e["detail"] == op and enter >= 0 and exit_ < 0:
            exit_ = i
        elif e["kind"] == "transition" and enter >= 0 and trans < 0:
            d = e["detail"]
            if d.get("source") == source and d.get("target") == target:
                trans = i
    assert enter >= 0, f"operation_entered {op} missing in {events}"
    assert exit_ > enter, f"operation_exited {op} must follow entry"
    assert enter < trans < exit_, (
        f"transition {source}->{target} must lie between {op} entry {enter} and exit {exit_}, got {trans}"
    )


# ---- illegal sequence: refused, state unchanged, no transition ----------------


def test_depart_before_board_is_refused_state_unchanged():
    async def run():
        async with client_session() as session:
            await session.call_tool("use_load_model", {"path": str(FLIGHT)})
            await session.call_tool("use_run_soil", {"script": "!new Flight('f')"})
            before = json.loads((await session.read_resource(EVENTS_URI)).contents[0].text)
            n_before = sum(1 for e in before["events"] if e["kind"] == "transition")

            ran = structured(await session.call_tool("use_run_soil", {"script": "!f.depart()"}))
            st = structured(await session.call_tool("use_get_state", {}))
            after = json.loads((await session.read_resource(EVENTS_URI)).contents[0].text)
            n_after = sum(1 for e in after["events"] if e["kind"] == "transition")
            return ran, st, n_before, n_after

    ran, st, n_before, n_after = anyio.run(run)
    assert ran["ok"] is False, ran
    obj = next(o for o in st["objects"] if o["name"] == "f")
    assert _state_of(obj) == "planned"
    assert n_after == n_before, "a refused call must record no transition event"


# ---- state invariant refusal (stateinv-psm) -----------------------------------


def test_set5_refused_target_state_invariant_false():
    async def run():
        async with client_session() as session:
            await session.call_tool("use_load_model", {"path": str(STATEINV)})
            await session.call_tool("use_run_soil", {"script": "!new T('a')"})
            ran = structured(await session.call_tool("use_run_soil", {"script": "!a.set5()"}))
            x = structured(await session.call_tool("use_eval", {"ocl": "T.allInstances()->any(true).x"}))
            st = structured(await session.call_tool("use_get_state", {}))
            return ran, x, st

    ran, x, st = anyio.run(run)
    assert ran["ok"] is False, ran
    assert "Target state invariant result: false" in json.dumps(ran), ran
    assert str(x["value"]) == "0", x
    obj = next(o for o in st["objects"] if o["name"] == "a")
    assert _state_of(obj) == "zero"


# ---- dispenser: check default vs include_state_invariants ---------------------


def test_dispenser_check_state_invariants_default_and_included():
    async def run():
        async with client_session() as session:
            await session.call_tool("use_load_model", {"path": str(DISPENSER)})
            await session.call_tool(
                "use_run_soil",
                {"script": "!new Dispenser('d')\n!d.accept(10)\n!d.accept(100)"},
            )
            st = structured(await session.call_tool("use_get_state", {}))
            # direct write breaks the current state's invariant
            await session.call_tool("use_run_soil", {"script": "!d.amount := 5"})
            default = structured(await session.call_tool("use_check", {}))
            included = structured(
                await session.call_tool("use_check", {"include_state_invariants": True})
            )
            return st, default, included

    st, default, included = anyio.run(run)
    obj = next(o for o in st["objects"] if o["name"] == "d")
    assert _state_of(obj) == "enoughCoins"

    # Default check: USE's own verdict is clean; state_invariants lists the violation.
    assert default["ok"] is True, default
    assert "state_invariants_note" in default
    si = {e["state"]: e for e in default["state_invariants"] if e["object"] == "d"}
    assert si["enoughCoins"]["status"] == "violated", default["state_invariants"]
    base_failures = default["failures"]

    # Included: ok false, failures +1, a failed entry tagged kind state_invariant.
    assert included["ok"] is False, included
    assert included["failures"] == base_failures + 1, included
    kinds = [f.get("kind") for f in included["failed"]]
    assert "state_invariant" in kinds, included["failed"]


# ---- live: a state invariant change notifies use://invariants -----------------


class Collector:
    def __init__(self):
        self.updated = []

    async def __call__(self, message):
        if isinstance(message, ResourceUpdatedNotification):
            self.updated.append(message.params.uri)

    def count(self, uri):
        return sum(1 for u in self.updated if u == uri)


@asynccontextmanager
async def live_session(collector):
    params = server_parameters()
    async with stdio_client(params) as (read, write):
        async with ClientSession(read, write, message_handler=collector) as session:
            await session.initialize()
            yield session


def _subscribe(session, uri):
    with warnings.catch_warnings():
        warnings.simplefilter("ignore", MCPDeprecationWarning)
        return session.subscribe_resource(uri)


def test_state_invariant_change_notifies_invariants_subscriber():
    async def run():
        collector = Collector()
        async with live_session(collector) as session:
            await session.call_tool("use_load_model", {"path": str(DISPENSER)})
            # Drive to enoughCoins BEFORE subscribing so setup is not counted.
            await session.call_tool(
                "use_run_soil",
                {"script": "!new Dispenser('d')\n!d.accept(10)\n!d.accept(100)"},
            )
            await _subscribe(session, INVARIANTS_URI)
            await anyio.sleep(SETTLE)
            before = collector.count(INVARIANTS_URI)

            # Direct write breaks enoughCoins' state invariant -> the invariants
            # document changes (state_invariants now lists it violated) -> one
            # notification.
            await session.call_tool("use_run_soil", {"script": "!d.amount := 5"})
            await anyio.sleep(SETTLE)
            after = collector.count(INVARIANTS_URI)
            doc = json.loads((await session.read_resource(INVARIANTS_URI)).contents[0].text)
            return before, after, doc

    before, after, doc = anyio.run(run)
    assert after == before + 1, "a state invariant status change should notify once"
    si = {e["state"]: e for e in doc["state_invariants"] if e["object"] == "d"}
    assert si["enoughCoins"]["status"] == "violated", doc["state_invariants"]


def test_model_without_state_machines_has_empty_state_invariants():
    async def run():
        collector = Collector()
        async with live_session(collector) as session:
            await session.call_tool("use_load_model", {"path": str(SMOKE)})
            await _subscribe(session, INVARIANTS_URI)
            await anyio.sleep(SETTLE)
            # A change to a non-state-machine model touches class invariants but
            # the state_invariants list stays empty.
            await session.call_tool("use_run_soil", {"script": "!new Item('a')\n!a.n := -1"})
            await anyio.sleep(SETTLE)
            doc = json.loads((await session.read_resource(INVARIANTS_URI)).contents[0].text)
            return doc

    doc = anyio.run(run)
    assert doc["state_invariants"] == [], doc
