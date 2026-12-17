package dev.usemcp.lsp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;

import org.junit.jupiter.api.Test;

/**
 * N4b: the exact source extents {@link ModelIndex} now carries for constraints,
 * operations and state-machine states/transitions, decided by USE's own grammar
 * ({@link GrammarSpans}). Each case checks the extent's text (via its char
 * offsets) and its {@link ModelIndex.Span} (1-based line, 0-based UTF-16 column,
 * end exclusive) against the source.
 */
class ModelIndexSpansTest {

    private static String src(String text, ModelIndex.Extent e) {
        assertNotNull(e, "extent expected");
        return text.substring(e.start(), e.end());
    }

    private static ModelIndex.Constraint inv(ModelIndex ix, String name) {
        return ix.invariants().stream().filter(i -> i.name().text().equals(name)).findFirst()
                .orElseThrow(() -> new AssertionError("no inv " + name));
    }

    private static ModelIndex.Op op(ModelIndex ix, String name) {
        return ix.classes().stream().flatMap(c -> c.operations().stream())
                .filter(o -> o.name().text().equals(name)).findFirst()
                .orElseThrow(() -> new AssertionError("no op " + name));
    }

    /** The Span recomputed from the char offsets, so span and offsets must agree. */
    private static void spanMatchesOffsets(String text, ModelIndex.Extent e) {
        int line = 1;
        int col = 0;
        for (int i = 0; i < e.start(); i++) {
            if (text.charAt(i) == '\n') {
                line++;
                col = 0;
            } else {
                col++;
            }
        }
        assertEquals(line, e.span().startLine(), "start line");
        assertEquals(col, e.span().startCol(), "start col (UTF-16)");
        for (int i = e.start(); i < e.end(); i++) {
            if (text.charAt(i) == '\n') {
                line++;
                col = 0;
            } else {
                col++;
            }
        }
        assertEquals(line, e.span().endLine(), "end line");
        assertEquals(col, e.span().endCol(), "end col (UTF-16, exclusive)");
    }

    private static final String COMMENTED = String.join("\n",
            "model M",
            "class A",
            "  attributes",
            "    x : Integer",
            "    y : Integer",
            "  constraints",
            "    inv i1: self.x > 0 -- trailing",
            "      -- a comment line inside the body",
            "",
            "      and self.y > 0 /* trailing block */",
            "    inv i2: self.x > 1 inv i3: (self.y",
            "      > 2)",
            "end",
            "");

    @Test
    void invariantBodyWithCommentLineBlankLineAndTrailingBlockComment() {
        ModelIndex ix = ModelIndex.of(COMMENTED, null);
        assertTrue(ix.isGood());
        ModelIndex.Constraint i1 = inv(ix, "i1");
        String clause = src(COMMENTED, i1.clause());
        assertTrue(clause.startsWith("inv i1:"), clause);
        assertTrue(clause.endsWith("and self.y > 0"), "ends at the last expression token: " + clause);
        assertTrue(clause.contains("-- a comment line inside the body"), "inner comment line is inside");
        assertFalse(clause.contains("trailing block"), "a trailing block comment is outside the clause");
        String expr = src(COMMENTED, i1.expr());
        assertTrue(expr.startsWith("self.x > 0") && expr.endsWith("and self.y > 0"), expr);
        assertEquals(i1.clause().end(), i1.expr().end(), "the expression ends where the clause ends");
        spanMatchesOffsets(COMMENTED, i1.clause());
        assertEquals(7, i1.clause().span().startLine());
        assertEquals(4, i1.clause().span().startCol());
        assertEquals(10, i1.clause().span().endLine());
    }

    @Test
    void twoConstraintsOnOneLineHaveDisjointExtents() {
        ModelIndex ix = ModelIndex.of(COMMENTED, null);
        ModelIndex.Constraint i2 = inv(ix, "i2");
        ModelIndex.Constraint i3 = inv(ix, "i3");
        assertEquals("inv i2: self.x > 1", src(COMMENTED, i2.clause()));
        assertEquals("self.x > 1", src(COMMENTED, i2.expr()));
        assertEquals("inv i3: (self.y\n      > 2)", src(COMMENTED, i3.clause()));
        assertTrue(i2.clause().end() < i3.clause().start(), "disjoint");
        assertEquals(i2.clause().span().startLine(), i3.clause().span().startLine(), "same line");
        spanMatchesOffsets(COMMENTED, i2.clause());
        spanMatchesOffsets(COMMENTED, i3.clause());
    }

    @Test
    void crlfLineEndings() {
        String crlf = COMMENTED.replace("\n", "\r\n");
        ModelIndex ix = ModelIndex.of(crlf, null);
        assertTrue(ix.isGood());
        ModelIndex.Constraint i1 = inv(ix, "i1");
        String clause = src(crlf, i1.clause());
        assertTrue(clause.startsWith("inv i1:") && clause.endsWith("and self.y > 0"), clause);
        assertTrue(clause.contains("\r\n"), "CRLF kept inside the multi-line body");
        assertEquals(7, i1.clause().span().startLine());
        assertEquals(10, i1.clause().span().endLine());
        // The end column counts the line's characters only (the CR belongs to the previous line).
        assertEquals("      and self.y > 0".length(), i1.clause().span().endCol());
        ModelIndex.Constraint i3 = inv(ix, "i3");
        assertEquals("inv i3: (self.y\r\n      > 2)", src(crlf, i3.clause()));
    }

    @Test
    void nonAsciiBeforeTheDeclarationCountsUtf16Units() {
        // An astral character (two UTF-16 units) and a BMP accent before the clause.
        String text = String.join("\n",
                "model M",
                "class A",
                "  attributes",
                "    x : String",
                "  constraints",
                "    /* \uD83D\uDE00 é */ inv u: self.x <> 'é\uD83D\uDE00'",
                "end",
                "");
        ModelIndex ix = ModelIndex.of(text, null);
        assertTrue(ix.isGood());
        ModelIndex.Constraint u = inv(ix, "u");
        assertEquals("inv u: self.x <> 'é\uD83D\uDE00'", src(text, u.clause()));
        String line = "    /* \uD83D\uDE00 é */ ";
        assertEquals(line.length(), u.clause().span().startCol(), "UTF-16 column, astral counts two");
        spanMatchesOffsets(text, u.clause());
        spanMatchesOffsets(text, u.expr());
    }

    @Test
    void contextFormInvariantAndPrePostClauses() {
        String text = String.join("\n",
                "model M",
                "class A",
                "  attributes",
                "    x : Integer",
                "  operations",
                "    f(a : Integer,",
                "      b : Integer) : Integer",
                "      pre p1: a > 0 -- note",
                "      post q1: result > 0",
                "        and result < 10",
                "    g() begin self.x := 1 end",
                "    h() : Integer = self.x + 1",
                "end",
                "constraints",
                "context A inv c1: self.x > 5",
                "");
        ModelIndex ix = ModelIndex.of(text, null);
        assertTrue(ix.isGood());
        assertEquals("inv c1: self.x > 5", src(text, inv(ix, "c1").clause()));

        ModelIndex.Op f = op(ix, "f");
        assertEquals("f(a : Integer,\n      b : Integer) : Integer", src(text, f.sigExtent()),
                "the signature spans the multi-line parameter list and the result type");
        assertNull(f.body(), "f has no body");
        assertEquals("pre p1: a > 0", src(text, f.pres().get(0).clause()));
        assertEquals("a > 0", src(text, f.pres().get(0).expr()));
        assertEquals("post q1: result > 0\n        and result < 10", src(text, f.posts().get(0).clause()),
                "a multi-line post");
        assertTrue(src(text, f.whole()).endsWith("and result < 10"), "the whole op ends after its post");

        ModelIndex.Op g = op(ix, "g");
        assertEquals("g()", src(text, g.sigExtent()));
        assertEquals("begin self.x := 1 end", src(text, g.body()));
        ModelIndex.Op h = op(ix, "h");
        assertEquals("h() : Integer", src(text, h.sigExtent()));
        assertEquals("= self.x + 1", src(text, h.body()));
        spanMatchesOffsets(text, f.sigExtent());
    }

    @Test
    void stateMachineStatesAndTransitionsInDeclarationOrderWithExtents() {
        String text = String.join("\n",
                "model M",
                "class A",
                "  attributes",
                "    x : Integer",
                "  operations",
                "    g() begin end",
                "    k() begin end",
                "  statemachines",
                "    psm L",
                "      states",
                "        s : initial",
                "        zed",
                "        alpha [self.x > 0]",
                "        mid",
                "      transitions",
                "        s -> zed { create }",
                "        zed -> alpha { [self.x > 0] g() }",
                "        alpha -> mid { k() }",
                "        mid -> zed { g() } -- loop",
                "    end",
                "end",
                "");
        ModelIndex ix = ModelIndex.of(text, null);
        assertTrue(ix.isGood());
        ModelIndex.StateMachine sm = ix.classes().get(0).stateMachines().get(0);
        assertEquals(List.of("s", "zed", "alpha", "mid"),
                sm.states().stream().map(s -> s.name().text()).toList(), "declaration order");
        assertEquals("s : initial", src(text, sm.states().get(0).extent()));
        assertEquals("alpha [self.x > 0]", src(text, sm.states().get(2).extent()));
        assertTrue(sm.states().get(2).hasInvariant());
        assertFalse(sm.states().get(1).hasInvariant());
        assertEquals(List.of("s", "zed", "alpha", "mid"),
                sm.transitions().stream().map(ModelIndex.SmTransition::source).toList());
        assertEquals("s -> zed { create }", src(text, sm.transitions().get(0).extent()));
        assertNull(sm.transitions().get(0).trigger(), "create carries no trigger operation");
        assertEquals("zed -> alpha { [self.x > 0] g() }", src(text, sm.transitions().get(1).extent()));
        assertTrue(sm.transitions().get(1).guarded());
        assertFalse(sm.transitions().get(2).guarded());
        assertEquals("mid -> zed { g() }", src(text, sm.transitions().get(3).extent()),
                "the trailing comment is outside the transition");
        for (ModelIndex.SmTransition t : sm.transitions()) {
            spanMatchesOffsets(text, t.extent());
        }
    }

    @Test
    void unparsableTextKeepsNoExtents() {
        ModelIndex ix = ModelIndex.of("model M\nclass A\n  constraints\n    inv x: (\nend\n", null);
        assertFalse(ix.isGood(), "a syntax error yields no (new) index");
    }
}
