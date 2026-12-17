package dev.usemcp.lsp;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import org.eclipse.lsp4j.Diagnostic;
import org.eclipse.lsp4j.DiagnosticRelatedInformation;
import org.eclipse.lsp4j.DiagnosticSeverity;
import org.eclipse.lsp4j.DiagnosticTag;
import org.eclipse.lsp4j.Location;
import org.eclipse.lsp4j.Range;

import dev.usemcp.host.InvariantStatus;

/**
 * Enrichment of the live (task L3) diagnostics with the two standard-LSP signals
 * the N4 contract asks for, computed <b>only from what a run actually showed</b>:
 *
 * <ul>
 *   <li><b>Vacuity tag (N4b).</b> After a completed run, an invariant that ended
 *       {@code satisfied} <em>and was never seen violated or undefined by any
 *       statement of the run</em> gets a {@code Hint} on its declaration line. It
 *       is tagged {@link DiagnosticTag#Unnecessary} only when a probe of the final
 *       state ({@code UseHost.vacuousInvariants()}) showed it <b>vacuous</b> in the
 *       sense of {@code skill/use-authoring/references/vacuity.md}: no instance of
 *       its class, a top-level {@code forAll} over an empty collection, an
 *       {@code implies} with a false premise, or an always-false {@code if} guard.
 *       An invariant that held over real objects is not vacuous and gets no tag,
 *       only the text "held in this run; not shown to fail". An invariant that
 *       failed at any point, or that the run never reached, gets neither.</li>
 *   <li><b>Related information on a violation.</b> A violated invariant's
 *       diagnostic carries one {@link DiagnosticRelatedInformation} per offending
 *       object, each pointing at the {@code !new} that created the object in the
 *       attached script (resolved through {@link SoilIndex}). A
 *       {@code codeDescription} link is deliberately not added: no stable public
 *       URL for a USE invariant exists yet (N4 §2).</li>
 * </ul>
 *
 * <p>Pure logic: the {@link LiveRunner} owns the run and the positions; this class
 * only decides which invariants earned a tag and builds the related-information
 * locations. It never executes anything.
 */
final class EnrichedDiagnostics {

    private EnrichedDiagnostics() {
    }

    /** Message text of the untagged hint for an invariant the run never saw fail; shared with the tests. */
    static final String HELD_TEXT = "held in this run of ";
    /** Message text of the Unnecessary-tagged hint for an invariant the probe showed vacuous. */
    static final String VACUOUS_TEXT = "held vacuously in this run of ";

    /**
     * The simple names of invariants that this run showed to be
     * <b>never-failed</b>: satisfied in the final state and never violated or
     * undefined by any statement of the run. These earn a hint (tagged only when
     * vacuous, see {@link #heldHint}). {@code everFailed} holds the simple
     * names of invariants that failed at some point in the run (from the
     * per-statement deltas or the final state); those are excluded even if the
     * final state is satisfied.
     *
     * @param finalInvariants the final-state status of every invariant
     * @param everFailed      simple names seen violated/undefined at any point
     * @return the simple names to tag, in model order, never {@code null}
     */
    static List<String> neverFailed(List<InvariantStatus> finalInvariants, Set<String> everFailed) {
        List<String> out = new ArrayList<>();
        if (finalInvariants == null) {
            return out;
        }
        for (InvariantStatus s : finalInvariants) {
            if (!InvariantStatus.SATISFIED.equals(s.status())) {
                continue; // a failing invariant is reported as a violation, not tagged
            }
            String simple = simpleName(s.name());
            if (everFailed != null && everFailed.contains(simple)) {
                continue; // it failed earlier in the run: it was exercised
            }
            out.add(simple);
        }
        return out;
    }

    /**
     * Qualified names (as {@link InvariantStatus#name()} reports them, e.g.
     * {@code Class::inv}) of invariants that ended satisfied and never failed.
     * {@code everFailed} may hold qualified or simple names; matching by qualified
     * name prevents invariants of the same name on different classes from masking
     * one another.
     */
    static List<String> neverFailedQualified(List<InvariantStatus> finalInvariants,
            Set<String> everFailed) {
        List<String> out = new ArrayList<>();
        if (finalInvariants == null) {
            return out;
        }
        for (InvariantStatus s : finalInvariants) {
            if (!InvariantStatus.SATISFIED.equals(s.status())) {
                continue;
            }
            String q = s.name();
            if (everFailed != null && (everFailed.contains(q)
                    || (!q.contains("::") && everFailed.contains(simpleName(q))))) {
                continue;
            }
            out.add(q);
        }
        return out;
    }

    /**
     * The vacuity reason the final-state probe ({@code UseHost.vacuousInvariants()})
     * gave for the invariant, or null when it did not show the invariant vacuous.
     * When {@code name} is qualified ({@code Class::inv}), only an exact qualified
     * match is returned so two classes sharing an invariant name never collide.
     */
    static String vacuityReason(java.util.Map<String, String> vacuous, String name) {
        if (vacuous == null || name == null) {
            return null;
        }
        if (name.contains("::")) {
            return vacuous.get(name);
        }
        for (java.util.Map.Entry<String, String> e : vacuous.entrySet()) {
            if (simpleName(e.getKey()).equals(name)) {
                return e.getValue();
            }
        }
        return null;
    }

    /**
     * The hint for an invariant the run never saw fail, on its declaration line.
     * Only when the probe showed it <b>vacuous</b> ({@code reason} non-null) is it
     * tagged {@link DiagnosticTag#Unnecessary} (rendered faded): the rule held
     * because there was nothing for it to constrain. Otherwise it held over real
     * objects, which is not vacuity, so it gets no tag and only says it was not
     * shown to fail.
     *
     * @param range      the {@code inv <name>} declaration line range (LSP)
     * @param invName    the invariant's simple name (for the message)
     * @param scriptName the script the run executed
     * @param reason     the probe's vacuity reason, or null
     */
    static Diagnostic heldHint(Range range, String invName, String scriptName, String reason) {
        String label = simpleName(invName);
        Diagnostic d = new Diagnostic(range, reason == null
                ? label + " " + HELD_TEXT + scriptName + "; not shown to fail"
                : label + " " + VACUOUS_TEXT + scriptName + ": " + reason
                        + "; add a probe that can violate it");
        d.setSeverity(DiagnosticSeverity.Hint);
        d.setSource(LiveRunner.SOURCE);
        if (reason != null) {
            d.setTags(List.of(DiagnosticTag.Unnecessary));
        }
        return d;
    }

    /**
     * Related-information locations for the offenders of a violated invariant:
     * one per offending object, each at the {@code !new} that created it in the
     * script (when the index can find it). Offenders the script never created
     * (for example objects a loop built, or that a coalesced run cannot name)
     * are skipped rather than guessed.
     *
     * @param scriptUri the attached script's URI (the related-info target file)
     * @param index     the script's object index ({@link SoilIndex#of})
     * @param pm         a position mapper over the script text
     * @param offenders offending object names (from {@link InvariantStatus#offenders()})
     * @return the related-information list (possibly empty), never {@code null}
     */
    static List<DiagnosticRelatedInformation> offenderInfo(
            String scriptUri, SoilIndex index, PositionMapper pm, List<String> offenders) {
        List<DiagnosticRelatedInformation> out = new ArrayList<>();
        if (scriptUri == null || index == null || pm == null || offenders == null) {
            return out;
        }
        for (String name : offenders) {
            SoilIndex.Obj obj = index.creationOf(name);
            if (obj == null) {
                continue; // not created by a !new we can point at: do not guess
            }
            Range range = pm.fullLine(obj.line() - 1); // Obj.line is 1-based
            out.add(new DiagnosticRelatedInformation(
                    new Location(scriptUri, range), "created here: " + name));
        }
        return out;
    }

    private static String simpleName(String qualified) {
        if (qualified == null) {
            return "";
        }
        int colon = qualified.lastIndexOf("::");
        return colon >= 0 ? qualified.substring(colon + 2) : qualified;
    }
}
