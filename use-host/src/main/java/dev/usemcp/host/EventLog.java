package dev.usemcp.host;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import com.google.common.eventbus.Subscribe;

import org.tzi.use.uml.sys.MObject;
import org.tzi.use.uml.sys.events.AttributeAssignedEvent;
import org.tzi.use.uml.sys.events.ClassInvariantChangedEvent;
import org.tzi.use.uml.sys.events.LinkDeletedEvent;
import org.tzi.use.uml.sys.events.LinkInsertedEvent;
import org.tzi.use.uml.sys.events.ObjectCreatedEvent;
import org.tzi.use.uml.sys.events.ObjectDestroyedEvent;
import org.tzi.use.uml.sys.events.OperationEnteredEvent;
import org.tzi.use.uml.sys.events.OperationExitedEvent;
import org.tzi.use.uml.sys.events.StatementExecutedEvent;
import org.tzi.use.uml.sys.events.TransitionEvent;

/**
 * Subscribes to a USE {@code MSystem} event bus and records the structural and
 * behavioural events it publishes during {@code execute}. Each recorded
 * {@link Entry} carries a monotonic {@code seq}, a {@code kind} drawn from the
 * fixed vocabulary below, a human-readable {@code detail}, and a wall-clock
 * {@code timestamp} (epoch millis).
 *
 * <p>Event kinds: {@code object_created}, {@code object_destroyed},
 * {@code attribute_assigned}, {@code link_inserted}, {@code link_deleted},
 * {@code operation_entered}, {@code operation_exited},
 * {@code statement_executed}, {@code invariant_changed}, {@code transition}.
 *
 * <p>Most kinds carry a human-readable {@code String} detail; the
 * {@code transition} kind carries a structured map
 * {@code {machine, source, target[, object]}} instead (the {@code object} key is
 * present only when the {@link TransitionEvent} exposes the instance it fired
 * for; USE 7.5.0's event does not always, so the key is omitted when it cannot
 * be determined). {@code detail} is therefore typed {@link Object}; all values
 * are JSON-native (strings or maps of strings).
 *
 * <p>Not thread-safe beyond what the Guava {@code EventBus} guarantees for a
 * single registered subscriber; {@link UseHost} drives it on one thread.
 */
public final class EventLog {

    /** One recorded event. {@code detail} is a {@code String} for every kind except {@code transition}, which is a map. */
    public record Entry(long seq, String kind, Object detail, long timestamp) {}

    private final AtomicLong seq = new AtomicLong(0);
    private final List<Entry> entries = new ArrayList<>();

    private synchronized void record(String kind, Object detail) {
        entries.add(new Entry(seq.incrementAndGet(), kind, detail, System.currentTimeMillis()));
    }

    /** All events recorded so far, oldest first. */
    public synchronized List<Entry> all() {
        return List.copyOf(entries);
    }

    /** The last {@code n} events (or all of them if fewer have been recorded). */
    public synchronized List<Entry> last(int n) {
        if (n <= 0) {
            return List.of();
        }
        int from = Math.max(0, entries.size() - n);
        return List.copyOf(entries.subList(from, entries.size()));
    }

    /** Current number of recorded events. */
    public synchronized int size() {
        return entries.size();
    }

    // ---- Guava @Subscribe handlers -------------------------------------------

    @Subscribe
    public void onObjectCreated(ObjectCreatedEvent e) {
        MObject o = e.getCreatedObject();
        record("object_created", o.cls().name() + " " + o.name());
    }

    @Subscribe
    public void onObjectDestroyed(ObjectDestroyedEvent e) {
        MObject o = e.getDestroyedObject();
        record("object_destroyed", o.cls().name() + " " + o.name());
    }

    @Subscribe
    public void onAttributeAssigned(AttributeAssignedEvent e) {
        record("attribute_assigned",
                e.getObject().name() + "." + e.getAttribute().name() + " := "
                        + (e.getValue() == null ? "null" : e.getValue().toString()));
    }

    @Subscribe
    public void onLinkInserted(LinkInsertedEvent e) {
        record("link_inserted", e.getAssociation().name());
    }

    @Subscribe
    public void onLinkDeleted(LinkDeletedEvent e) {
        record("link_deleted", e.getAssociation().name());
    }

    @Subscribe
    public void onOperationEntered(OperationEnteredEvent e) {
        record("operation_entered", e.getOperationCall().getOperation().name());
    }

    @Subscribe
    public void onOperationExited(OperationExitedEvent e) {
        record("operation_exited", e.getOperationCall().getOperation().name());
    }

    @Subscribe
    public void onStatementExecuted(StatementExecutedEvent e) {
        record("statement_executed", String.valueOf(e.getStatement()));
    }

    @Subscribe
    public void onInvariantChanged(ClassInvariantChangedEvent e) {
        record("invariant_changed",
                e.getInvariant().qualifiedName() + " " + e.getChange());
    }

    /**
     * Record a protocol state machine {@code transition}. The detail is a map
     * {@code {machine, source, target}} and, when the {@link TransitionEvent}
     * exposes the instance it fired for, an {@code object} key naming it.
     *
     * <p>USE 7.5.0's {@code TransitionEvent} reliably carries the state machine
     * and the transition (and thus its source and target vertices); whether it
     * also names the object varies, so the object is discovered by a tolerant
     * reflective probe over a few common accessor names and the {@code object}
     * key is simply omitted when none applies. The transition fires on the bus
     * between the triggering operation's {@code operation_entered} and
     * {@code operation_exited} events.
     */
    @Subscribe
    public void onTransition(TransitionEvent e) {
        java.util.Map<String, Object> detail = new java.util.LinkedHashMap<>();
        detail.put("machine", e.getStateMachine().name());
        detail.put("source", e.getTransition().getSource() == null
                ? null : e.getTransition().getSource().name());
        detail.put("target", e.getTransition().getTarget() == null
                ? null : e.getTransition().getTarget().name());
        String object = transitionObjectName(e);
        if (object != null) {
            detail.put("object", object);
        }
        record("transition", detail);
    }

    /**
     * Best-effort discovery of the object a {@link TransitionEvent} fired for.
     * USE's event does not expose it under a stable accessor across releases, so
     * this tries a few common names reflectively and returns {@code null} when
     * none yields an {@link MObject}.
     */
    private static String transitionObjectName(TransitionEvent e) {
        for (String m : new String[]{"getSourceObject", "getObject", "getInstance", "getSource"}) {
            try {
                Object r = e.getClass().getMethod(m).invoke(e);
                if (r instanceof MObject o) {
                    return o.name();
                }
            } catch (ReflectiveOperationException ignore) {
                // try the next candidate accessor
            }
        }
        return null;
    }
}
