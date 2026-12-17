package dev.usemcp.lsp;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import org.antlr.runtime.ANTLRStringStream;
import org.antlr.runtime.CommonTokenStream;
import org.antlr.runtime.Token;

import org.tzi.use.parser.ParseErrorHandler;
import org.tzi.use.parser.use.ASTModel;
import org.tzi.use.parser.use.USELexer;
import org.tzi.use.parser.use.USEParser;

/**
 * A structural index of a {@code .use} model, built by driving USE's ANTLR
 * {@code USEParser} directly so the declarations carry their source
 * <b>tokens</b> (line and column), which {@code USECompiler} discards (spike
 * L-S1 &sect;2: {@code USECompiler} returns only an {@code MModel}; the model AST
 * is never exposed, so a language server must run the parser itself).
 *
 * <p>The parser's AST nodes live in {@code org.tzi.use.parser.use},
 * {@code .ocl} and {@code .use.statemachines}. Most of their token-bearing
 * fields are {@code private}/{@code protected} with no getter, so this class
 * reads them reflectively &mdash; the same route the spike proved
 * ({@code spike-lsp/Spike.java} q2). Public accessors are used where they exist
 * ({@code getName()}, {@code nameToken()}, {@code getRolename()},
 * {@code getfAssociationEnds()}).
 *
 * <p><b>Positions.</b> An ANTLR {@link Token} reports a <em>1-based</em> line and
 * a <em>0-based</em> character column. {@link PositionMapper} expects USE's
 * convention of a 1-based line <em>and</em> a 1-based column, so every column is
 * read as {@code token.getCharPositionInLine() + 1}. All ranges returned here are
 * therefore in USE coordinates; the providers map them to LSP through
 * {@link PositionMapper}.
 *
 * <p><b>Never throws.</b> The USE parser has no error recovery (spike &sect;6): a
 * syntax error aborts {@code model()} with a {@code RecognitionException} and no
 * partial tree. {@link #of(String, String)} catches every {@link Throwable} and,
 * on failure, returns the <em>last good index</em> recorded for that document URI
 * (or an empty index before any parse ever succeeded). The syntax-error
 * diagnostics are the job of L1 ({@code Analyzer}); this class is silent about
 * them.
 *
 * <p>Instances are immutable. The last-good cache is a small static map keyed by
 * document URI; it holds at most one index per open document and is overwritten
 * on every successful parse.
 */
final class ModelIndex {

    // ---- the indexed shapes --------------------------------------------------

    /**
     * A source span, closed at the start and open at the end. Lines are 1-based
     * (ANTLR's); columns are 0-based UTF-16 code units (see {@link Name}).
     * {@code endLine}/{@code endCol} are exclusive.
     */
    record Span(int startLine, int startCol, int endLine, int endCol) {
    }

    /**
     * A name token's position and text. {@code line} is 1-based (ANTLR's line);
     * {@code col} is the <b>0-based UTF-16 code-unit</b> column exactly as ANTLR
     * reports it ({@code getCharPositionInLine()} counts {@code char}s, i.e.
     * UTF-16 units &mdash; confirmed from {@code ANTLRStringStream.consume()}).
     * LSP also uses 0-based UTF-16 columns, so a provider maps a {@link Name} to
     * an LSP position <em>directly</em> ({@code line-1}, {@code col}) with no
     * code-point round-trip, which keeps tokens after an astral (surrogate-pair)
     * character correctly placed.
     */
    record Name(String text, int line, int col) {
        /** The exclusive end column (0-based UTF-16), i.e. {@code col + length}. */
        int endCol() {
            return col + (text == null ? 0 : text.length());
        }
    }

    /** A model attribute: its name, declared type text and owning class. */
    record Attr(Name name, String type, String className) {
    }

    /** A parameter of an operation. */
    record Param(String name, String type) {
    }

    /**
     * An exact source extent decided by USE's grammar ({@link GrammarSpans}): the
     * {@link Span} plus the char offsets {@code [start, end)} into the parsed
     * text, so {@code text.substring(start, end)} is the construct's source.
     */
    record Extent(Span span, int start, int end) {
    }

    /**
     * An operation: name, parameter list, optional result type, pre/post clauses.
     * {@code span} is the outline range (L2b). {@code sigExtent} runs from the
     * name through {@code )} and an optional result type (a multi-line parameter
     * list included), {@code body} is the {@code begin ... end} or
     * {@code = expression} body (null when there is none), {@code whole} the
     * entire definition with its pre/post clauses. Any of the three is null when
     * the grammar could not confirm it.
     */
    record Op(Name name, List<Param> params, String resultType,
              List<Constraint> pres, List<Constraint> posts, String className, Span span,
              Extent sigExtent, Extent body, Extent whole, boolean soilBody) {
        Op(Name name, List<Param> params, String resultType,
           List<Constraint> pres, List<Constraint> posts, String className, Span span) {
            this(name, params, resultType, pres, posts, className, span, null, null, null, false);
        }

        Op(Name name, List<Param> params, String resultType,
           List<Constraint> pres, List<Constraint> posts, String className, Span span,
           Extent sigExtent, Extent body, Extent whole) {
            this(name, params, resultType, pres, posts, className, span, sigExtent, body, whole, false);
        }

        String signature() {
            StringBuilder sb = new StringBuilder(name.text()).append('(');
            for (int i = 0; i < params.size(); i++) {
                if (i > 0) {
                    sb.append(", ");
                }
                Param p = params.get(i);
                sb.append(p.name()).append(" : ").append(p.type());
            }
            sb.append(')');
            if (resultType != null) {
                sb.append(" : ").append(resultType);
            }
            return sb.toString();
        }
    }

    /**
     * An invariant / pre / post clause: kind, name, OCL text and declaration line.
     * {@code clause} is the whole clause from its {@code inv}/{@code pre}/{@code post}
     * keyword to the last token of its expression; {@code expr} is the expression
     * alone (both null when the grammar could not confirm them). {@code annotated}
     * is true when the clause carries {@code @} annotations.
     */
    record Constraint(String kind, Name name, String oclText, int declLine, String owner,
                      Extent clause, Extent expr, boolean annotated) {
        Constraint(String kind, Name name, String oclText, int declLine, String owner) {
            this(kind, name, oclText, declLine, owner, null, null, false);
        }
    }

    /**
     * A state of a state machine: {@code extent} is the whole state definition,
     * {@code hasInvariant} is true when it declares a state invariant.
     */
    record SmState(Name name, String type, Extent extent, boolean hasInvariant) {
        SmState(Name name, String type) {
            this(name, type, null, false);
        }
    }

    /**
     * A transition of a state machine. {@code trigger} is the operation name
     * (null for the {@code create} transition out of the initial state);
     * {@code guarded} is true when it has a guard or a postcondition, and
     * {@code hasArgs} when its trigger call lists arguments. {@code extent} runs
     * from the source state to the closing {@code }}.
     */
    record SmTransition(Name name, String source, String target, String trigger,
                        Extent extent, boolean guarded, boolean hasArgs) {
        SmTransition(Name name, String source, String target, String trigger) {
            this(name, source, target, trigger, null, false, false);
        }
    }

    /**
     * A protocol state machine owned by a class. States and transitions are in
     * declaration (source) order.
     */
    record StateMachine(Name name, List<SmState> states, List<SmTransition> transitions, Span span) {
    }

    /** One end of an association: its class name token, optional role and multiplicity. */
    record AssocEnd(Name className, String role, Name roleName, String multiplicity) {
    }

    /** An association declaration. */
    record Assoc(Name name, List<AssocEnd> ends, Span span) {
    }

    /**
     * A class declaration with its members. {@code parents} are the names after
     * {@code <} in declaration order (a name may not resolve to a class: the
     * model then does not compile in USE, see {@link Hierarchy}); {@code isAbstract}
     * is true for {@code abstract class}.
     */
    record Cls(Name name, List<Attr> attributes, List<Op> operations,
               List<StateMachine> stateMachines, List<Constraint> invariants, Span span,
               List<Name> parents, boolean isAbstract) {
    }

    /** An enumeration declaration with its literals. */
    record Enum(Name name, List<Name> literals, Span span) {
    }

    // ---- the index -----------------------------------------------------------

    private final String modelName;
    private final Name modelNameToken;
    private final List<Enum> enums;
    private final List<Cls> classes;
    private final List<Assoc> associations;
    /** All invariants (class-local and context-form), in declaration order. */
    private final List<Constraint> invariants;
    /** Context-form operation clauses ({@code context C::op() ...}): class name and context line. */
    private final List<Constraint> opContexts;
    /** The default-channel tokens of the parse (N2: reference and rename scanning). */
    private final List<Tok> tokens;
    private final boolean good;

    private ModelIndex(String modelName, Name modelNameToken, List<Enum> enums,
                       List<Cls> classes, List<Assoc> associations,
                       List<Constraint> invariants, List<Constraint> opContexts,
                       List<Tok> tokens, boolean good) {
        this.tokens = tokens;
        this.modelName = modelName;
        this.modelNameToken = modelNameToken;
        this.enums = enums;
        this.classes = classes;
        this.associations = associations;
        this.invariants = invariants;
        this.opContexts = opContexts;
        this.good = good;
    }

    static ModelIndex empty() {
        return new ModelIndex(null, null, List.of(), List.of(), List.of(), List.of(), List.of(), List.of(), false);
    }

    String modelName() {
        return modelName;
    }

    Name modelNameToken() {
        return modelNameToken;
    }

    List<Enum> enums() {
        return enums;
    }

    List<Cls> classes() {
        return classes;
    }

    List<Assoc> associations() {
        return associations;
    }

    List<Constraint> invariants() {
        return invariants;
    }

    /** Context-form operation headers; {@code owner} is the class name, {@code declLine} the context line. */
    List<Constraint> opContexts() {
        return opContexts;
    }

    /** The tokens (default channel) of the parse this index came from; empty for a fallback. */
    List<Tok> tokens() {
        return tokens;
    }

    /** True when this index came from a successful parse (not a fallback/empty). */
    boolean isGood() {
        return good;
    }

    // ---- last-good cache -----------------------------------------------------

    /** Last good index per document URI (overwritten on every successful parse). */
    private static final Map<String, ModelIndex> LAST_GOOD = new ConcurrentHashMap<>();

    /** Forget a document's cached index (called on close). */
    static void forget(String uri) {
        if (uri != null) {
            LAST_GOOD.remove(uri);
        }
    }

    /**
     * Build an index for the given {@code .use} text. On a parse failure the last
     * good index for {@code uri} is returned (or an empty index). Never throws.
     *
     * @param text the model source
     * @param uri  the document URI (the cache key); may be null for a one-off parse
     */
    static ModelIndex of(String text, String uri) {
        ModelIndex fresh = tryParse(text);
        if (fresh != null && fresh.isGood()) {
            if (uri != null) {
                LAST_GOOD.put(uri, fresh);
            }
            return fresh;
        }
        if (uri != null) {
            ModelIndex prev = LAST_GOOD.get(uri);
            if (prev != null) {
                return prev;
            }
        }
        return empty();
    }

    /** Attempt a parse; returns a good index, or null on any failure. */
    private static ModelIndex tryParse(String text) {
        if (text == null || text.isBlank()) {
            return null;
        }
        try {
            USELexer lexer = new USELexer(new ANTLRStringStream(text));
            CommonTokenStream cts = new CommonTokenStream(lexer);
            USEParser parser = new USEParser(cts);
            ParseErrorHandler handler = new ParseErrorHandler("<lsp>", new PrintWriter(new StringWriter()));
            parser.init(handler);
            ASTModel ast = parser.model();
            if (ast == null || handler.errorCount() > 0) {
                return null;
            }
            // The stream is fully consumed after model(); its token list carries
            // the closing `end`/`}` tokens the AST discards, so declaration spans
            // can reach the real end of the declaration (L2b).
            return build(ast, new TokenSpans(cts.getTokens()), new GrammarSpans(cts));
        } catch (Throwable t) {
            // No recovery in USE's parser; any failure means "no good index".
            return null;
        }
    }

    // ---- AST -> index --------------------------------------------------------

    private static ModelIndex build(ASTModel ast, TokenSpans tok, GrammarSpans gs) {
        Token nameTok = (Token) field(ast, "fName");
        Name modelName = name(nameTok);
        String modelNameStr = modelName == null ? null : modelName.text();

        List<Enum> enums = new ArrayList<>();
        for (Object e : listField(ast, "fEnumTypeDefs")) {
            Enum en = buildEnum(e, tok);
            if (en != null) {
                enums.add(en);
            }
        }

        List<Cls> classes = new ArrayList<>();
        List<Constraint> invariants = new ArrayList<>();
        for (Object c : listField(ast, "fClasses")) {
            Cls cls = buildClass(c, tok, gs);
            if (cls != null) {
                classes.add(cls);
                invariants.addAll(cls.invariants());
            }
        }

        List<Assoc> assocs = new ArrayList<>();
        for (Object a : listField(ast, "fAssociations")) {
            Assoc assoc = buildAssoc(a, tok);
            if (assoc != null) {
                assocs.add(assoc);
            }
        }

        // context-form invariants: ASTConstraintDefinition with fType (context
        // class) and fInvariantClauses.
        for (Object cd : listField(ast, "fConstraints")) {
            String ctx = typeText(field(cd, "fType"));
            for (Object clause : asList(field(cd, "fInvariantClauses"))) {
                Constraint inv = buildInvariantClause(clause, ctx, gs);
                if (inv != null) {
                    invariants.add(inv);
                }
            }
        }

        // context-form operation clauses (`context C::op(...) : T pre/post ...`):
        // record the context line for scope lookup AND parse each pre/post clause
        // with its exact grammar extent, attaching it to the matching Op.
        List<Constraint> opContexts = new ArrayList<>();
        for (Object pp : listField(ast, "fPrePosts")) {
            Token cls = (Token) field(pp, "fClassName");
            Token op = (Token) field(pp, "fOpName");
            if (cls != null && op != null) {
                opContexts.add(new Constraint("context", name(op), null, cls.getLine(), cls.getText()));
                int paramCount = asList(field(pp, "fParamList")).size();
                Op target = findOp(classes, cls.getText(), op.getText(), paramCount);
                String owner = cls.getText() + "::" + op.getText();
                for (Object clause : asList(field(pp, "fPrePostClauses"))) {
                    Constraint ctr = buildPrePostClause(clause, op.getLine(), owner, gs);
                    if (target != null) {
                        if ("post".equals(ctr.kind())) {
                            target.posts().add(ctr);
                        } else {
                            target.pres().add(ctr);
                        }
                    }
                }
            }
        }

        return new ModelIndex(modelNameStr, modelName, enums, classes, assocs, invariants,
                opContexts, tok.tokens(), true);
    }

    private static Enum buildEnum(Object e, TokenSpans tok) {
        Name n = nameFromGetName(e);
        if (n == null) {
            return null;
        }
        List<Name> literals = new ArrayList<>();
        for (Object t : asList(field(e, "fIdList"))) {
            Name ln = name((Token) t);
            if (ln != null) {
                literals.add(ln);
            }
        }
        // enum spans from `enum` to its closing `}` (L2b §2). Fall back to the
        // last literal's end when the brace cannot be located.
        Span span = tok.braceSpan(n, lastName(literals, n));
        return new Enum(n, literals, span);
    }

    private static Cls buildClass(Object c, TokenSpans tok, GrammarSpans gs) {
        Name n = nameFromGetName(c);
        if (n == null) {
            return null;
        }
        String className = n.text();

        List<Attr> attrs = new ArrayList<>();
        for (Object a : asList(field(c, "fAttributes"))) {
            Attr attr = buildAttr(a, className);
            if (attr != null) {
                attrs.add(attr);
            }
        }
        List<Op> ops = new ArrayList<>();
        for (Object o : asList(field(c, "fOperations"))) {
            Op op = buildOp(o, className, tok, gs, c);
            if (op != null) {
                ops.add(op);
            }
        }
        List<StateMachine> sms = new ArrayList<>();
        for (Object sm : asList(field(c, "stateMachines"))) {
            StateMachine m = buildStateMachine(sm, tok, gs);
            if (m != null) {
                sms.add(m);
            }
        }
        List<Constraint> invs = new ArrayList<>();
        for (Object clause : asList(field(c, "fInvariantClauses"))) {
            Constraint inv = buildInvariantClause(clause, className, gs);
            if (inv != null) {
                invs.add(inv);
            }
        }

        // A class spans from its `class` keyword (or a preceding `abstract`) to
        // the matching closing `end` (L2b §1). Fall back to the last member's
        // name when the keyword/end cannot be located in the token stream.
        Name last = n;
        for (Attr a : attrs) {
            last = latest(last, a.name());
        }
        for (Op o : ops) {
            last = latest(last, o.name());
        }
        for (Constraint i : invs) {
            last = latest(last, i.name());
        }
        Span span = tok.endSpan(n, last, CLASS_OPENERS);
        List<Name> parents = new ArrayList<>();
        for (Object t : asList(field(c, "fSuperClassifiers"))) {
            Name pn = t instanceof Token tk ? name(tk) : null;
            if (pn != null) {
                parents.add(pn);
            }
        }
        boolean isAbstract = Boolean.TRUE.equals(invoke(c, "isAbstract"));
        return new Cls(n, attrs, ops, sms, invs, span, List.copyOf(parents), isAbstract);
    }

    private static Attr buildAttr(Object a, String className) {
        Token nt = invokeToken(a, "nameToken");
        Name n = name(nt);
        if (n == null) {
            return null;
        }
        String type = typeText(field(a, "fType"));
        return new Attr(n, type, className);
    }

    private static Op buildOp(Object o, String className, TokenSpans tok, GrammarSpans gs, Object classAst) {
        Token nameTok = (Token) field(o, "fName");
        Name n = name(nameTok);
        if (n == null) {
            return null;
        }
        List<Param> params = new ArrayList<>();
        for (Object p : asList(field(o, "fParamList"))) {
            Token pn = invokeToken(p, "name");
            String ptype = typeText(invoke(p, "getType"));
            params.add(new Param(pn == null ? "?" : pn.getText(), ptype));
        }
        String result = typeText(field(o, "fType"));
        if ("?".equals(result)) {
            result = null;
        }
        List<Constraint> pres = new ArrayList<>();
        List<Constraint> posts = new ArrayList<>();
        String opOwner = className + "::" + n.text();
        for (Object clause : asList(field(o, "fPrePostClauses"))) {
            Constraint ctr = buildPrePostClause(clause, n.line(), opOwner, gs);
            if ("post".equals(ctr.kind())) {
                posts.add(ctr);
            } else {
                pres.add(ctr);
            }
        }
        // An operation spans from its name to the `end` of a `begin ... end`
        // body, or to the end of its signature when there is no body; pre/post
        // clauses do not extend the range (L2b §4).
        Span span = tok.opSpan(n);
        GrammarSpans.OpExtents ex = gs.operation(nameTok, classAst);
        return new Op(n, params, result, pres, posts, className, span,
                ex.sig(), ex.body(), ex.whole(), ex.soilBody());
    }

    private static Constraint buildPrePostClause(Object clause, int fallbackLine, String owner,
            GrammarSpans gs) {
        Token kindTok = (Token) field(clause, "fToken");
        String kind = kindTok == null ? "" : kindTok.getText();
        Name cn = name((Token) field(clause, "fName"));
        String ocl = exprText(field(clause, "fExpr"));
        int line = cn != null ? cn.line() : (kindTok != null ? kindTok.getLine() : fallbackLine);
        Extent whole = gs.prePostClause(kindTok);
        Extent expr = gs.expression(exprStart(field(clause, "fExpr")), whole);
        return new Constraint(kind, cn, ocl, line, owner, whole, expr, annotated(clause));
    }

    private static Op findOp(List<Cls> classes, String clsName, String opName, int paramCount) {
        for (Cls c : classes) {
            if (!clsName.equals(c.name().text())) {
                continue;
            }
            Op fallback = null;
            for (Op o : c.operations()) {
                if (opName.equals(o.name().text())) {
                    if (o.params().size() == paramCount) {
                        return o;
                    }
                    if (fallback == null) {
                        fallback = o;
                    }
                }
            }
            return fallback;
        }
        return null;
    }

    private static Constraint buildInvariantClause(Object clause, String owner, GrammarSpans gs) {
        Token nameTok = (Token) field(clause, "fName");
        Name cn = name(nameTok);
        if (cn == null) {
            return null;
        }
        String ocl = exprText(field(clause, "fExpr"));
        boolean existential = clause.getClass().getSimpleName().contains("Existential");
        Extent whole = existential ? null : gs.invariantClause(nameTok);
        Extent expr = existential ? null : gs.expression(exprStart(field(clause, "fExpr")), whole);
        return new Constraint("inv", cn, ocl, cn.line(), owner, whole, expr, annotated(clause));
    }

    /** The start token of an {@code ASTExpression} (its public {@code getStartToken()}). */
    private static Token exprStart(Object astExpr) {
        return invokeToken(astExpr, "getStartToken");
    }

    /** True when an {@code ASTAnnotatable} carries at least one annotation. */
    private static boolean annotated(Object node) {
        Object a = field(node, "annotations");
        return a instanceof Collection<?> col && !col.isEmpty();
    }

    private static StateMachine buildStateMachine(Object sm, TokenSpans tok, GrammarSpans gs) {
        Name n = name((Token) field(sm, "name"));
        if (n == null) {
            return null;
        }
        // The AST keeps states and transitions in hash sets; sort them back into
        // declaration order so every consumer sees a deterministic order.
        List<SmState> states = new ArrayList<>();
        for (Object s : asCollection(field(sm, "stateDefinitions"))) {
            Token nameTok = (Token) field(s, "name");
            Name sn = name(nameTok);
            Token typeTok = (Token) field(s, "type");
            if (sn != null) {
                states.add(new SmState(sn, typeTok == null ? null : typeTok.getText(),
                        gs.stateDefinition(nameTok), field(s, "stateInvariant") != null));
            }
        }
        states.sort((a, b) -> compareNames(a.name(), b.name()));
        List<SmTransition> transitions = new ArrayList<>();
        for (Object t : asCollection(field(sm, "transitionDefinition"))) {
            Token src = (Token) field(t, "source");
            Token tgt = (Token) field(t, "target");
            Token opn = (Token) field(t, "operationName");
            Name srcName = name(src);
            if (srcName != null) {
                boolean guarded = field(t, "preCondition") != null || field(t, "postCondition") != null;
                boolean hasArgs = !asList(field(t, "operationArgs")).isEmpty();
                transitions.add(new SmTransition(srcName,
                        src.getText(),
                        tgt == null ? null : tgt.getText(),
                        opn == null ? null : opn.getText(),
                        gs.transitionDefinition(src), guarded, hasArgs));
            }
        }
        transitions.sort((a, b) -> compareNames(a.name(), b.name()));
        // A state machine spans from its `psm` keyword to its matching `end`
        // (L2b §5). Fall back to the name token when they cannot be located.
        Span span = tok.endSpan(n, n, PSM_OPENERS);
        return new StateMachine(n, List.copyOf(states), List.copyOf(transitions), span);
    }

    /** Source order of two names (line, then column). */
    private static int compareNames(Name a, Name b) {
        return a.line() != b.line() ? Integer.compare(a.line(), b.line()) : Integer.compare(a.col(), b.col());
    }

    private static Assoc buildAssoc(Object a, TokenSpans tok) {
        Name n = name((Token) field(a, "fName"));
        if (n == null) {
            return null;
        }
        List<AssocEnd> ends = new ArrayList<>();
        Object endList = invoke(a, "getfAssociationEnds");
        for (Object e : asList(endList)) {
            Name cls = name((Token) field(e, "fName"));
            Token roleTok = invokeToken(e, "getRolename");
            Name roleName = name(roleTok);
            String role = roleTok != null ? roleTok.getText()
                    : (String) invoke(e, "getClassName");
            String mult = toStringOrNull(field(e, "fMultiplicity"));
            if (cls != null) {
                ends.add(new AssocEnd(cls, role, roleName, mult));
            }
        }
        Name last = n;
        for (AssocEnd e : ends) {
            last = latest(last, e.className());
        }
        // An association (and its associationclass/composition/aggregation
        // forms) spans from its keyword to the matching `end` (L2b §3).
        return new Assoc(n, ends, tok.endSpan(n, last, ASSOC_OPENERS));
    }

    // ---- reflection helpers --------------------------------------------------

    /** Read a (possibly private/protected) field by name, walking the hierarchy. */
    private static Object field(Object obj, String name) {
        if (obj == null) {
            return null;
        }
        for (Class<?> k = obj.getClass(); k != null && k != Object.class; k = k.getSuperclass()) {
            try {
                Field f = k.getDeclaredField(name);
                f.setAccessible(true);
                return f.get(obj);
            } catch (NoSuchFieldException ignore) {
                // try the superclass
            } catch (RuntimeException | IllegalAccessException ignore) {
                return null;
            }
        }
        return null;
    }

    /** Invoke a no-arg method by name, or null on any failure. */
    private static Object invoke(Object obj, String method) {
        if (obj == null) {
            return null;
        }
        try {
            var m = obj.getClass().getMethod(method);
            m.setAccessible(true);
            return m.invoke(obj);
        } catch (ReflectiveOperationException | RuntimeException e) {
            return null;
        }
    }

    private static Token invokeToken(Object obj, String method) {
        Object v = invoke(obj, method);
        return v instanceof Token t ? t : null;
    }

    /** The {@code getName()} token as a {@link Name} (ASTClassifier subclasses). */
    private static Name nameFromGetName(Object obj) {
        return name(invokeToken(obj, "getName"));
    }

    private static List<?> listField(Object obj, String name) {
        return asList(field(obj, name));
    }

    private static List<?> asList(Object v) {
        return v instanceof List<?> list ? list : List.of();
    }

    private static Collection<?> asCollection(Object v) {
        return v instanceof Collection<?> col ? col : List.of();
    }

    // ---- token / text helpers ------------------------------------------------

    /**
     * Convert an ANTLR token to a {@link Name}: 1-based line, 0-based UTF-16
     * column (both taken verbatim from the token, which already counts UTF-16
     * units). Returns null for a null token or null text.
     */
    private static Name name(Token t) {
        if (t == null || t.getText() == null) {
            return null;
        }
        return new Name(t.getText(), t.getLine(), t.getCharPositionInLine());
    }

    /** The displayed text of an {@code ASTType}, or {@code "?"} when absent. */
    private static String typeText(Object astType) {
        String s = toStringOrNull(astType);
        return s == null ? "?" : s.strip();
    }

    /** The OCL text of an {@code ASTExpression} via its {@code getStringRep()}. */
    private static String exprText(Object astExpr) {
        if (astExpr == null) {
            return "";
        }
        Object s = invoke(astExpr, "getStringRep");
        if (s instanceof String str && !str.isBlank()) {
            return str.strip();
        }
        String ts = toStringOrNull(astExpr);
        return ts == null ? "" : ts.strip();
    }

    private static String toStringOrNull(Object o) {
        return o == null ? null : o.toString();
    }

    // ---- span helpers --------------------------------------------------------

    /** A span from {@code start} to {@code end} (both names in USE coordinates). */
    private static Span spanOf(Name start, Name end) {
        if (start == null) {
            return null;
        }
        if (end == null) {
            end = start;
        }
        return new Span(start.line(), start.col(), end.line(), end.endCol());
    }

    /** The later of two names (by line then column); nulls ignored. */
    private static Name latest(Name a, Name b) {
        if (a == null) {
            return b;
        }
        if (b == null) {
            return a;
        }
        if (b.line() > a.line() || (b.line() == a.line() && b.col() > a.col())) {
            return b;
        }
        return a;
    }

    private static Name lastName(List<Name> names, Name fallback) {
        Name last = fallback;
        for (Name n : names) {
            last = latest(last, n);
        }
        return last;
    }

    // ---- token-stream span resolution (L2b) ----------------------------------

    /**
     * Keywords that open a {@code class}-family declaration, used to find the
     * declaration's leading keyword before the name token. {@code abstract} is a
     * modifier (handled specially) and is deliberately absent.
     */
    private static final Set<String> CLASS_OPENERS =
            Set.of("class", "associationclass");

    /** Keywords that open an association-family declaration. */
    private static final Set<String> ASSOC_OPENERS =
            Set.of("association", "associationclass", "composition", "aggregation");

    /** The keyword that opens a protocol state machine. */
    private static final Set<String> PSM_OPENERS = Set.of("psm");

    /**
     * Every keyword that opens a block closed by exactly one {@code end}. Used to
     * balance nesting when scanning for a declaration's matching {@code end}:
     * {@code class}/{@code associationclass} and the association forms, a
     * {@code psm} state machine, and an operation's {@code begin ... end} body.
     * {@code abstract} is a modifier, not an opener.
     */
    private static final Set<String> END_OPENERS = Set.of(
            "class", "associationclass", "association", "composition",
            "aggregation", "psm", "begin");

    /** Tokens that terminate an operation signature scan (no body case). */
    private static final Set<String> OP_SIG_BOUNDARY = Set.of(
            "begin", "pre", "post", "end", "attributes", "operations",
            "statemachines", "constraints", "association", "associationclass",
            "composition", "aggregation", "class", "abstract", "context", "inv");

    /**
     * Resolves declaration end positions from the parser's token stream. The AST
     * discards the closing {@code end}/{@code }} tokens, so the only way to make
     * an outline range cover the whole declaration is to scan the tokens (L2b).
     *
     * <p>Only default-channel tokens are kept, so keyword-like words inside
     * comments or whitespace never affect nesting. All positions are in USE
     * coordinates (1-based line, 0-based UTF-16 column), matching {@link Name}.
     */
    private static final class TokenSpans {

        private final List<Token> toks;

        TokenSpans(List<?> all) {
            List<Token> kept = new ArrayList<>();
            if (all != null) {
                for (Object o : all) {
                    if (o instanceof Token t
                            && t.getChannel() == Token.DEFAULT_CHANNEL
                            && t.getType() != Token.EOF
                            && t.getText() != null) {
                        kept.add(t);
                    }
                }
            }
            this.toks = kept;
        }

        /** The kept tokens as {@link Tok}s (identifier flag from the lexer's IDENT type). */
        List<Tok> tokens() {
            List<Tok> out = new ArrayList<>(toks.size());
            for (Token t : toks) {
                out.add(new Tok(t.getText(), t.getLine(), t.getCharPositionInLine(),
                        t.getType() == USELexer.IDENT));
            }
            return List.copyOf(out);
        }

        /** Index of the token matching {@code name}'s position/text, or -1. */
        private int indexOfName(Name name) {
            if (name == null) {
                return -1;
            }
            for (int i = 0; i < toks.size(); i++) {
                Token t = toks.get(i);
                if (t.getLine() == name.line()
                        && t.getCharPositionInLine() == name.col()
                        && name.text().equals(t.getText())) {
                    return i;
                }
            }
            return -1;
        }

        private static String lc(Token t) {
            String s = t.getText();
            return s == null ? "" : s.toLowerCase();
        }

        private static int endCol(Token t) {
            String s = t.getText();
            return t.getCharPositionInLine() + (s == null ? 0 : s.length());
        }

        /**
         * The span from a declaration's leading keyword (one of {@code openers},
         * or an {@code abstract} immediately before a {@code class}) to its
         * matching {@code end}. Falls back to {@code spanOf(name, fallbackEnd)}
         * when the keyword or the {@code end} cannot be located.
         */
        Span endSpan(Name name, Name fallbackEnd, Set<String> openers) {
            int nameIdx = indexOfName(name);
            if (nameIdx < 0) {
                return spanOf(name, fallbackEnd);
            }
            int kw = keywordBefore(nameIdx, openers);
            if (kw < 0) {
                return spanOf(name, fallbackEnd);
            }
            int start = kw;
            // A leading `abstract` modifier extends the span's start leftwards.
            if (kw > 0 && "abstract".equals(lc(toks.get(kw - 1)))
                    && "class".equals(lc(toks.get(kw)))) {
                start = kw - 1;
            }
            int endIdx = matchingEnd(kw);
            Token startTok = toks.get(start);
            if (endIdx < 0) {
                return spanOf(name, fallbackEnd);
            }
            Token endTok = toks.get(endIdx);
            return new Span(startTok.getLine(), startTok.getCharPositionInLine(),
                    endTok.getLine(), endCol(endTok));
        }

        /**
         * The span from an {@code enum} keyword to its closing {@code }}. Falls
         * back to {@code spanOf(name, fallbackEnd)} when either is missing.
         */
        Span braceSpan(Name name, Name fallbackEnd) {
            int nameIdx = indexOfName(name);
            if (nameIdx < 0) {
                return spanOf(name, fallbackEnd);
            }
            int kw = keywordBefore(nameIdx, Set.of("enum"));
            if (kw < 0) {
                return spanOf(name, fallbackEnd);
            }
            int depth = 0;
            int close = -1;
            for (int i = kw; i < toks.size(); i++) {
                String s = toks.get(i).getText();
                if ("{".equals(s)) {
                    depth++;
                } else if ("}".equals(s)) {
                    depth--;
                    if (depth == 0) {
                        close = i;
                        break;
                    }
                }
            }
            if (close < 0) {
                return spanOf(name, fallbackEnd);
            }
            Token startTok = toks.get(kw);
            Token endTok = toks.get(close);
            return new Span(startTok.getLine(), startTok.getCharPositionInLine(),
                    endTok.getLine(), endCol(endTok));
        }

        /**
         * The span of an operation: from its name to the {@code end} of a
         * {@code begin ... end} body, or to the end of its signature when there
         * is no body (L2b §4). {@code pre}/{@code post} clauses never extend it.
         */
        Span opSpan(Name name) {
            int nameIdx = indexOfName(name);
            if (nameIdx < 0) {
                return new Span(name.line(), name.col(), name.line(), name.endCol());
            }
            int startLine = name.line();
            int startCol = name.col();
            int i = nameIdx + 1;
            int lastEndLine = name.line();
            int lastEndCol = name.endCol();
            // Parameter list: consume from the first `(` to its matching `)`.
            int parenDepth = 0;
            boolean sawOpen = false;
            while (i < toks.size()) {
                Token t = toks.get(i);
                String s = t.getText();
                if ("(".equals(s)) {
                    parenDepth++;
                    sawOpen = true;
                } else if (")".equals(s)) {
                    parenDepth--;
                }
                if (sawOpen && parenDepth == 0) {
                    lastEndLine = t.getLine();
                    lastEndCol = endCol(t);
                    i++;
                    break;
                }
                if (sawOpen) {
                    lastEndLine = t.getLine();
                    lastEndCol = endCol(t);
                }
                if (!sawOpen && OP_SIG_BOUNDARY.contains(lc(t))) {
                    // No parameter list (e.g. a body-less op without parens).
                    break;
                }
                if (sawOpen) {
                    i++;
                } else {
                    // advance over the name..'(' gap
                    i++;
                }
            }
            // Result type: an optional `: Type` after the parameter list.
            if (i < toks.size() && ":".equals(toks.get(i).getText())) {
                i++; // consume ':'
                int rp = 0;
                while (i < toks.size()) {
                    Token t = toks.get(i);
                    String s = t.getText();
                    if (rp == 0 && OP_SIG_BOUNDARY.contains(lc(t))) {
                        break;
                    }
                    if ("(".equals(s)) {
                        rp++;
                    } else if (")".equals(s)) {
                        rp--;
                    }
                    lastEndLine = t.getLine();
                    lastEndCol = endCol(t);
                    i++;
                }
            }
            // A body extends the span to the `begin ... end` closing `end`.
            if (i < toks.size() && "begin".equals(lc(toks.get(i)))) {
                int endIdx = matchingEnd(i);
                if (endIdx >= 0) {
                    Token endTok = toks.get(endIdx);
                    return new Span(startLine, startCol, endTok.getLine(), endCol(endTok));
                }
            }
            return new Span(startLine, startCol, lastEndLine, lastEndCol);
        }

        /**
         * The nearest token at or before {@code nameIdx} whose lowercase text is
         * in {@code openers}, scanning leftwards. Returns -1 when none is found.
         */
        private int keywordBefore(int nameIdx, Set<String> openers) {
            for (int i = nameIdx; i >= 0; i--) {
                if (openers.contains(lc(toks.get(i)))) {
                    return i;
                }
            }
            return -1;
        }

        /**
         * The index of the {@code end} that closes the block opened at
         * {@code openIdx}, balancing every nested {@link #END_OPENERS}. Returns
         * -1 when the block is unterminated.
         */
        private int matchingEnd(int openIdx) {
            int depth = 0;
            for (int i = openIdx; i < toks.size(); i++) {
                String s = lc(toks.get(i));
                if (END_OPENERS.contains(s)) {
                    depth++;
                } else if ("end".equals(s)) {
                    depth--;
                    if (depth == 0) {
                        return i;
                    }
                }
            }
            return -1;
        }
    }
}
