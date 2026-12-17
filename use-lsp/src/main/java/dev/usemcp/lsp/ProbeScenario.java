package dev.usemcp.lsp;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The probing scenario for the illegal calls of a protocol state machine
 * (N4 refactoring 4, reworked in N4b), computed from the machine alone.
 *
 * <p>For each state of the machine, in declaration order, that the object can be
 * driven into, the script creates a fresh object, drives it there along the
 * <b>shortest legal path</b> from the initial state (the {@code create}
 * transition, then one call per transition, found by breadth-first search over
 * the transitions in declaration order), then calls one operation that has
 * <b>no transition from that state</b> although it triggers a transition
 * elsewhere in the machine. USE refuses such a call ("No valid transition
 * available in protocol state machine") and leaves the object in the state, which
 * the following {@code ? p.oclIsInState(S)} query shows. Every call is real and
 * uncommented; a state with no illegal call is named in a comment and skipped.
 *
 * <p>To keep every line's outcome certain, only what the machine decides alone
 * is used: path transitions without a guard, postcondition or call arguments,
 * into states without a state invariant; operations without parameters and
 * without preconditions (a precondition could refuse the call first, with a
 * different message). The class must be concrete, have no superclass and exactly
 * one state machine, and the initial state exactly one unguarded {@code create}
 * transition. Otherwise, or when no state has an illegal call, there is no
 * scenario ({@link #generate} returns null) and the action is not offered.
 */
final class ProbeScenario {

    private ProbeScenario() {
    }

    /** The scenario text for {@code sm} of {@code cls}, or null when none is certain. */
    static String generate(ModelIndex.Cls cls, ModelIndex.StateMachine sm, String modelFileName) {
        if (cls.isAbstract() || !cls.parents().isEmpty() || cls.stateMachines().size() != 1) {
            return null;
        }
        Map<String, ModelIndex.Op> usable = new LinkedHashMap<>();
        for (ModelIndex.Op op : cls.operations()) {
            if (op.params().isEmpty() && op.pres().isEmpty() && op.posts().isEmpty()
                    && op.soilBody()) {
                usable.putIfAbsent(op.name().text(), op);
            }
        }
        String start = startState(sm);
        if (start == null || state(sm, start) == null || state(sm, start).hasInvariant()) {
            return null;
        }
        Map<String, List<String>> paths = shortestPaths(sm, start, usable.keySet());
        Set<String> triggers = new HashSet<>();
        for (ModelIndex.SmTransition t : sm.transitions()) {
            if (t.trigger() != null) {
                triggers.add(t.trigger());
            }
        }
        String c = cls.name().text();
        String m = sm.name().text();
        StringBuilder sb = new StringBuilder();
        sb.append("-- use-model: ").append(modelFileName).append('\n');
        sb.append("-- Probe of the illegal calls of ").append(c).append("'s ").append(m)
                .append(" machine (generated from the machine).\n");
        sb.append("-- For each state: a fresh object is driven there along the shortest legal path\n");
        sb.append("-- from the initial state, then an operation with no transition from that state\n");
        sb.append("-- is called. USE refuses it (\"No valid transition available in protocol state\n");
        sb.append("-- machine\") and the object stays in the state, as the query after it shows.\n");
        int probes = 0;
        for (ModelIndex.SmState st : sm.states()) {
            String s = st.name().text();
            List<String> path = paths.get(s);
            if (isPseudo(st) && !"final".equals(st.type()) || path == null) {
                continue; // the initial pseudostate, or a state no certain path reaches
            }
            String illegal = illegalOp(sm, s, usable.keySet(), triggers);
            if (illegal == null) {
                sb.append("-- state ").append(s)
                        .append(": every operation that triggers a transition has one from here; no probe\n");
                continue;
            }
            String obj = "p_" + s;
            sb.append("-- state ").append(s).append('\n');
            sb.append("!new ").append(c).append("('").append(obj).append("')\n");
            for (String op : path) {
                sb.append('!').append(obj).append('.').append(op).append("()\n");
            }
            sb.append("-- no transition from ").append(s).append(" is triggered by ")
                    .append(illegal).append("()\n");
            sb.append('!').append(obj).append('.').append(illegal).append("()\n");
            sb.append("? ").append(obj).append(".oclIsInState(").append(s).append(")\n");
            probes++;
        }
        return probes == 0 ? null : sb.toString();
    }

    /** The target of the initial state's single unguarded {@code create} transition, or null. */
    private static String startState(ModelIndex.StateMachine sm) {
        List<ModelIndex.SmState> initials = sm.states().stream()
                .filter(s -> "initial".equals(s.type())).toList();
        if (initials.size() != 1) {
            return null;
        }
        String init = initials.get(0).name().text();
        List<ModelIndex.SmTransition> out = sm.transitions().stream()
                .filter(t -> init.equals(t.source())).toList();
        if (out.size() != 1 || out.get(0).trigger() != null || out.get(0).guarded()) {
            return null;
        }
        return out.get(0).target();
    }

    /**
     * Breadth-first shortest call paths from {@code start} over the transitions
     * whose outcome is certain (unguarded, no arguments, a usable trigger, into a
     * state without an invariant), in declaration order, so ties are broken
     * deterministically.
     */
    private static Map<String, List<String>> shortestPaths(ModelIndex.StateMachine sm, String start,
            Set<String> usable) {
        // Count ALL transitions per (source, trigger), guarded included: if two
        // transitions share a trigger from the same state, calling it is ambiguous
        // (e.g. a guarded edge competing with an unguarded one), so skip that edge.
        Map<String, Integer> triggerCount = new java.util.HashMap<>();
        for (ModelIndex.SmTransition t : sm.transitions()) {
            if (t.source() != null && t.trigger() != null) {
                triggerCount.merge(t.source() + "\u0000" + t.trigger(), 1, Integer::sum);
            }
        }
        Map<String, List<String>> paths = new LinkedHashMap<>();
        paths.put(start, List.of());
        Deque<String> queue = new ArrayDeque<>(List.of(start));
        while (!queue.isEmpty()) {
            String from = queue.removeFirst();
            for (ModelIndex.SmTransition t : sm.transitions()) {
                ModelIndex.SmState target = t.target() == null ? null : state(sm, t.target());
                if (!from.equals(t.source()) || t.trigger() == null || t.guarded() || t.hasArgs()
                        || triggerCount.getOrDefault(from + "\u0000" + t.trigger(), 0) != 1
                        || !usable.contains(t.trigger()) || target == null || target.hasInvariant()
                        || paths.containsKey(t.target())) {
                    continue;
                }
                List<String> p = new ArrayList<>(paths.get(from));
                p.add(t.trigger());
                paths.put(t.target(), List.copyOf(p));
                queue.addLast(t.target());
            }
        }
        return paths;
    }

    /** The first usable operation (declaration order) that triggers a transition, but none from {@code s}. */
    private static String illegalOp(ModelIndex.StateMachine sm, String s, Set<String> usable,
            Set<String> triggers) {
        Set<String> fromS = new HashSet<>();
        for (ModelIndex.SmTransition t : sm.transitions()) {
            if (s.equals(t.source()) && t.trigger() != null) {
                fromS.add(t.trigger());
            }
        }
        for (String op : usable) {
            if (triggers.contains(op) && !fromS.contains(op)) {
                return op;
            }
        }
        return null;
    }

    private static ModelIndex.SmState state(ModelIndex.StateMachine sm, String name) {
        for (ModelIndex.SmState st : sm.states()) {
            if (st.name().text().equals(name)) {
                return st;
            }
        }
        return null;
    }

    /** True for an {@code initial} or {@code final} pseudostate (any typed state). */
    static boolean isPseudo(ModelIndex.SmState st) {
        return st.type() != null;
    }
}
