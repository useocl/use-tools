package dev.usemcp.lsp;

import java.io.PrintWriter;
import java.io.StringWriter;

import org.antlr.runtime.CommonToken;
import org.antlr.runtime.CommonTokenStream;
import org.antlr.runtime.RecognitionException;
import org.antlr.runtime.Token;

import org.tzi.use.parser.ParseErrorHandler;
import org.tzi.use.parser.use.ASTClassifier;
import org.tzi.use.parser.use.USEParser;

/**
 * Exact source extents of model constructs, decided by USE's own grammar (N4b).
 *
 * <p>The USE AST keeps only a construct's <em>start</em> token (a constraint's
 * keyword and name, an expression's {@code getStartToken()}, an operation's name,
 * a transition's source); it never records where a construct ends, and
 * {@code ASTExpression.getStringRep()} is not set by the 7.5.0 grammar (it reads
 * {@code <no string representation>}). So the end is obtained by running the
 * <b>same {@link USEParser} rule</b> that produced the node again, on the token
 * stream of the parse that built the index, starting at the node's start token:
 * the last token that rule consumes ({@code LT(-1)}) is the construct's last
 * token. No text is scanned and no rule is approximated; a rule that reports any
 * error, throws, or does not start on a token of this stream yields {@code null},
 * and a caller that needs the extent must then refuse.
 *
 * <p>Positions follow {@link ModelIndex.Span}: 1-based line, 0-based UTF-16
 * column (ANTLR's), end exclusive. {@link ModelIndex.Extent} adds the char
 * offsets into the parsed text, so {@code text.substring(start, end)} is exactly
 * the construct's source, comments and line breaks inside it included.
 *
 * <p>Not thread-safe; used only while one {@link ModelIndex} is being built.
 */
final class GrammarSpans {

    /** One USE grammar rule, run with the stream positioned at its first token. */
    interface Rule {
        void parse(USEParser p) throws RecognitionException;
    }

    private final CommonTokenStream cts;

    GrammarSpans(CommonTokenStream cts) {
        this.cts = cts;
    }

    // ---- constructs ----------------------------------------------------------

    /** {@code inv name : expr}, from the {@code inv} keyword before {@code name}. */
    ModelIndex.Extent invariantClause(Token name) {
        Token kw = previous(name);
        if (kw == null || !"inv".equals(kw.getText())) {
            return null;
        }
        Token beforeKw = previous(kw);
        if (beforeKw != null && "existential".equals(beforeKw.getText())) {
            return null; // `existential inv`: not a plain clause, no extent
        }
        return rule(kw, USEParser::invariantClause);
    }

    /** {@code pre|post [name] : expr}, from its keyword token. */
    ModelIndex.Extent prePostClause(Token keyword) {
        return rule(keyword, USEParser::prePostClause);
    }

    /**
     * The OCL expression of a clause that ends at {@code clause}: it must follow
     * a {@code :} directly and the {@code expression} rule must end exactly where
     * the clause ends, so the expression is the clause's whole body.
     */
    ModelIndex.Extent expression(Token exprStart, ModelIndex.Extent clause) {
        if (clause == null || exprStart == null) {
            return null;
        }
        Token colon = previous(exprStart);
        if (colon == null || !":".equals(colon.getText())) {
            return null;
        }
        ModelIndex.Extent e = rule(exprStart, USEParser::expression);
        return e != null && e.end() == clause.end() ? e : null;
    }

    /** Extents of an operation: signature, body, whole definition, and whether the body is SOIL ({@code begin ... end}). */
    record OpExtents(ModelIndex.Extent sig, ModelIndex.Extent body, ModelIndex.Extent whole, boolean soilBody) {
    }

    /**
     * An operation's signature, body and whole definition, from its name token:
     * {@code sig} runs from the name through {@code )} and an optional {@code : Type}
     * (the {@code paramList} and {@code type} rules, so a parameter list may span
     * lines); {@code body} is {@code begin ... end} via {@code blockStat}
     * ({@code soilBody == true}) or {@code = expression} of a query operation
     * ({@code soilBody == false}), null when there is none; {@code whole} is the
     * entire {@code operationDefinition}, pre/post clauses included.
     */
    OpExtents operation(Token name, Object classifier) {
        Token sigEnd = endOf(name, p -> {
            cts.consume(); // the name
            if (!"(".equals(cts.LT(1).getText())) {
                throw new RecognitionException();
            }
            p.paramList();
            if (":".equals(cts.LT(1).getText())) {
                cts.consume();
                p.type();
            }
        });
        if (sigEnd == null) {
            return new OpExtents(null, null, null, false);
        }
        ModelIndex.Extent sig = extent(name, sigEnd);
        ModelIndex.Extent body = null;
        boolean soilBody = false;
        Token after = next(sigEnd);
        if (after != null && "begin".equals(after.getText())) {
            body = rule(after, USEParser::blockStat);
            soilBody = body != null;
        } else if (after != null && "=".equals(after.getText())) {
            Token exprStart = next(after);
            Token end = endOf(exprStart, USEParser::expression);
            body = end == null ? null : extent(after, end);
        }
        ModelIndex.Extent whole = classifier instanceof ASTClassifier c
                ? rule(name, p -> p.operationDefinition(c)) : null;
        return new OpExtents(sig, body, whole, soilBody);
    }

    /** A state definition {@code name [: type] [[invariant]]}, from its name. */
    ModelIndex.Extent stateDefinition(Token name) {
        return rule(name, USEParser::stateDefinition);
    }

    /** A transition {@code src -> tgt { ... }}, from its source token. */
    ModelIndex.Extent transitionDefinition(Token source) {
        return rule(source, USEParser::transitionDefinition);
    }

    // ---- mechanism -----------------------------------------------------------

    /** The extent of {@code rule} run at {@code start}, or null. */
    ModelIndex.Extent rule(Token start, Rule rule) {
        Token end = endOf(start, rule);
        return end == null ? null : extent(start, end);
    }

    /** The last token {@code rule} consumes when run at {@code start}, or null on any failure. */
    private Token endOf(Token start, Rule rule) {
        if (!onStream(start)) {
            return null;
        }
        try {
            USEParser p = new USEParser(cts);
            ParseErrorHandler h = new ParseErrorHandler("<span>", new PrintWriter(new StringWriter()));
            p.init(h);
            cts.seek(start.getTokenIndex());
            rule.parse(p);
            Token end = cts.LT(-1);
            if (h.errorCount() > 0 || end == null || end.getTokenIndex() < start.getTokenIndex()) {
                return null;
            }
            return end;
        } catch (Throwable t) {
            return null; // the grammar did not accept the construct here: no extent
        }
    }

    /** True when {@code t} is a default-channel token of this very stream. */
    private boolean onStream(Token t) {
        if (t == null || t.getChannel() != Token.DEFAULT_CHANNEL) {
            return false;
        }
        int i = t.getTokenIndex();
        return i >= 0 && i < cts.size() && cts.get(i) == t;
    }

    /** The default-channel token before {@code t}, or null. */
    Token previous(Token t) {
        if (!onStream(t)) {
            return null;
        }
        for (int i = t.getTokenIndex() - 1; i >= 0; i--) {
            Token k = cts.get(i);
            if (k.getChannel() == Token.DEFAULT_CHANNEL) {
                return k;
            }
        }
        return null;
    }

    /** The default-channel token after {@code t}, or null (EOF counts as none). */
    Token next(Token t) {
        if (!onStream(t)) {
            return null;
        }
        for (int i = t.getTokenIndex() + 1; i < cts.size(); i++) {
            Token k = cts.get(i);
            if (k.getType() == Token.EOF) {
                return null;
            }
            if (k.getChannel() == Token.DEFAULT_CHANNEL) {
                return k;
            }
        }
        return null;
    }

    /** The extent from {@code s} to {@code e} inclusive, or null if the tokens carry no offsets. */
    static ModelIndex.Extent extent(Token s, Token e) {
        if (!(s instanceof CommonToken cs) || !(e instanceof CommonToken ce)
                || e.getText() == null || e.getText().indexOf('\n') >= 0) {
            return null;
        }
        ModelIndex.Span span = new ModelIndex.Span(s.getLine(), s.getCharPositionInLine(),
                e.getLine(), e.getCharPositionInLine() + e.getText().length());
        return new ModelIndex.Extent(span, cs.getStartIndex(), ce.getStopIndex() + 1);
    }
}
