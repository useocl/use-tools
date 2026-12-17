package dev.usemcp.lsp;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import dev.usemcp.lsp.Mdl.Ty;

/**
 * Token cursor, variable scopes and word lists shared by the layers of the OCL
 * walker: {@link OclBase} (this) &lt; {@link OclTypes} (type expressions) &lt;
 * {@link OclNav} (members, collection operations, iterators) &lt; {@link OclScan}
 * (expressions). See {@link OclScan}.
 */
abstract class OclBase {

    static final Set<String> BINOPS = Set.of("and", "or", "xor", "implies", "=", "<>",
            "<", ">", "<=", ">=", "+", "-", "*", "/", "div", "mod");
    static final Set<String> STOP = Set.of("then", "else", "endif", "in", "do", "end",
            "into", "from", "pre", "post", "inv", "context", "constraints", "operations",
            "attributes", "statemachines", "association", "associationclass", "composition",
            "aggregation", "class", "abstract", "enum", "begin", "between", "derive", "init",
            "model", "psm", "existential");
    static final Set<String> ITERATORS = Set.of("select", "reject", "collect",
            "collectNested", "forAll", "exists", "any", "one", "isUnique", "sortedBy",
            "closure", "iterate");
    static final Set<String> KEEP_ELEMENT = Set.of("select", "reject", "sortedBy",
            "asSet", "asBag", "asSequence", "asOrderedSet", "first", "last", "any", "at",
            "excluding", "including", "union", "intersection", "append", "prepend",
            "subSequence", "reverse", "subOrderedSet", "symmetricDifference", "flatten",
            "selectByKind", "selectByType");
    static final Set<String> TYPE_ARG_OPS = Set.of("oclIsKindOf", "oclIsTypeOf",
            "oclAsType", "selectByKind", "selectByType");
    /** Built-in operations reachable with {@code .} (objects, strings, numbers, booleans). */
    static final Set<String> DOT_BUILTINS = Set.of("oclIsUndefined", "oclIsInvalid",
            "oclIsNew", "oclIsInState", "oclType", "allInstances", "size", "concat", "substring",
            "toInteger", "toReal", "toUpper", "toLower", "toUpperCase", "toLowerCase", "indexOf",
            "equalsIgnoreCase", "at", "characters", "startsWith", "endsWith", "trim", "abs",
            "floor", "round", "max", "min", "mod", "div", "toString", "isEmpty", "notEmpty",
            "first", "last", "not", "and", "or", "xor", "implies", "oclAsSet");
    static final Set<String> COLLECTION_WORDS =
            Set.of("Set", "Bag", "Sequence", "OrderedSet", "Collection");

    /** Variable scopes. */
    static final class Env {
        final Env up;
        final Map<String, Ty> vars = new HashMap<>();

        Env(Env up) {
            this.up = up;
        }

        Ty find(String n) {
            for (Env e = this; e != null; e = e.up) {
                Ty t = e.vars.get(n);
                if (t != null) {
                    return t;
                }
            }
            return null;
        }
    }

    final List<Tok> t;
    int p;
    final Mdl m;
    final Occurrences out;
    Env env = new Env(null);
    /** The class whose members bare names denote, or null. */
    ModelIndex.Cls self;
    boolean implicitSelf = true;
    Tok lastMember;

    OclBase(List<Tok> toks, Mdl m, Occurrences out) {
        this.t = toks;
        this.m = m;
        this.out = out;
    }

    int pos() {
        return p;
    }

    void pos(int i) {
        p = i;
    }

    /** The tokens from {@code skip} positions after the current one to the end. */
    List<Tok> rest(int skip) {
        return t.subList(Math.min(t.size(), p + skip), t.size());
    }

    Tok cur() {
        return p < t.size() ? t.get(p) : null;
    }

    Tok peek(int k) {
        return p + k < t.size() ? t.get(p + k) : null;
    }

    boolean isTok(String s) {
        Tok c = cur();
        return c != null && c.is(s);
    }

    abstract Ty expr();

    abstract Ty type();

    /** A word token (the lexer types some OCL operation names as keywords, not identifiers). */
    static boolean word(Tok c) {
        char f = c.text().charAt(0);
        return Character.isLetter(f) || f == '_';
    }

    static boolean literal(Tok c) {
        char f = c.text().charAt(0);
        return Character.isDigit(f) || f == '\'' || f == '"' || c.is("true") || c.is("false")
                || c.is("null");
    }

    /** The last member token this walker resolved or passed (for assignment targets). */
    Tok lastMember() {
        return lastMember;
    }

    Env push() {
        env = new Env(env);
        return env;
    }

    void pop() {
        env = env.up;
    }
}
