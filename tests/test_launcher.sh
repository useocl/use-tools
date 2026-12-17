#!/usr/bin/env bash
# test_launcher.sh - end-to-end tests for the re-use launcher and distribution.
#
# Builds the distribution, then checks:
#   1. `re-use version` exits 0 and prints a version line;
#   2. `re-use bogus` exits 2 (unknown subcommand);
#   3. a fake `java` reporting version 17 earlier on the PATH gives exit 3 and
#      the exact "Java 21 or later is required (found 17 ...)" message;
#   4. a dist copied to a directory whose name contains a space still starts
#      `re-use lsp` and answers `initialize` (verified by the conformance script);
#   5. a symlink to the launcher resolves and works.
#
# Every external step is wrapped in a 30 s timeout. The whole script is meant to
# finish well under the 3-minute build budget (the jars are assumed already
# built by `mvn -o -q package`; make-dist only copies them).
#
# PYTHON for the conformance script defaults to the project venv; override with
# $RE_USE_TEST_PYTHON.
set -u

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"

PYTHON="${RE_USE_TEST_PYTHON:-$(command -v python3 || true)}"

TIMEOUT="timeout 30"
command -v timeout >/dev/null 2>&1 || TIMEOUT=""   # best effort if absent

pass=0
fail=0
note() { printf '%s\n' "$*"; }
ok()   { pass=$((pass + 1)); note "ok    $1"; }
bad()  { fail=$((fail + 1)); note "FAIL  $1"; }

# A scratch area that is cleaned up on exit.
WORK="$(mktemp -d "${TMPDIR:-/tmp}/re-use-launcher.XXXXXX")"
cleanup() { rm -rf "$WORK"; }
trap cleanup EXIT

# ---- build the distribution ----
if $TIMEOUT bash scripts/make-dist.sh >"$WORK/dist.log" 2>&1; then
    ok "make-dist.sh builds the distribution"
else
    bad "make-dist.sh builds the distribution (see below)"
    cat "$WORK/dist.log"
    echo "RESULT: $pass passed, $fail failed"
    exit 1
fi

# Locate the built distribution directory and its launcher.
DIST_DIR="$(find dist -maxdepth 1 -type d -name 're-use-*' | sort | head -n 1)"
if [ -z "$DIST_DIR" ] || [ ! -x "$DIST_DIR/bin/re-use" ]; then
    bad "distribution contains an executable bin/re-use"
    echo "RESULT: $pass passed, $fail failed"
    exit 1
fi
RE_USE="$ROOT/$DIST_DIR/bin/re-use"

# ---- 1. version exits 0 ----
if out="$($TIMEOUT "$RE_USE" version 2>/dev/null)" && printf '%s' "$out" | grep -q '^re-use '; then
    ok "re-use version exits 0 and prints a version line ($out)"
else
    bad "re-use version exits 0 and prints a version line (got: ${out:-<none>})"
fi

# ---- 2. bogus subcommand exits 2 ----
$TIMEOUT "$RE_USE" bogus >/dev/null 2>&1
rc=$?
if [ "$rc" -eq 2 ]; then
    ok "re-use bogus exits 2"
else
    bad "re-use bogus exits 2 (got $rc)"
fi

# ---- 3. a fake java reporting 17 gives exit 3 and the message ----
FAKEBIN="$WORK/fakebin"
mkdir -p "$FAKEBIN"
cat > "$FAKEBIN/java" <<'EOF'
#!/bin/sh
# Fake java that reports version 17 on `-version` (to stderr, like the real one).
if [ "$1" = "-version" ]; then
    echo 'openjdk version "17.0.9" 2023-10-17' >&2
    echo 'OpenJDK Runtime Environment (build 17.0.9+9)' >&2
    echo 'OpenJDK 64-Bit Server VM (build 17.0.9+9, mixed mode)' >&2
    exit 0
fi
exit 0
EOF
chmod +x "$FAKEBIN/java"

# Put the fake java first on PATH, and make sure neither RE_USE_JAVA nor
# JAVA_HOME overrides it.
msg="$(RE_USE_JAVA= JAVA_HOME= PATH="$FAKEBIN:$PATH" $TIMEOUT "$RE_USE" lsp 2>&1 >/dev/null)"
rc=$?
if [ "$rc" -eq 3 ] && printf '%s' "$msg" | grep -q 'Java 21 or later is required (found 17'; then
    ok "fake java 17 -> exit 3 with the required-Java message"
else
    bad "fake java 17 -> exit 3 with the message (got rc=$rc, msg: $msg)"
fi

# ---- 4. a dist in a directory with a space starts lsp and answers initialize ----
SPACEDIR="$WORK/dir with space"
mkdir -p "$SPACEDIR"
cp -r "$DIST_DIR" "$SPACEDIR/re-use-dist"
SPACE_RE_USE="$SPACEDIR/re-use-dist/bin/re-use"
chmod +x "$SPACE_RE_USE"
if [ -n "$PYTHON" ] && [ -x "$PYTHON" ]; then
    if $TIMEOUT "$PYTHON" scripts/conformance/lsp_conformance.py \
            --cmd "'$SPACE_RE_USE' lsp" --root "$SPACEDIR" >"$WORK/conf-space.log" 2>&1; then
        ok "dist in a path with a space starts lsp and answers initialize"
    else
        bad "dist in a path with a space starts lsp and answers initialize (see below)"
        cat "$WORK/conf-space.log"
    fi
else
    bad "dist in a path with a space: no python available for the conformance script"
fi

# ---- 5. a symlink to the launcher resolves and works ----
LINK="$WORK/re-use-link"
ln -s "$SPACE_RE_USE" "$LINK"
if [ -n "$PYTHON" ] && [ -x "$PYTHON" ]; then
    if $TIMEOUT "$PYTHON" scripts/conformance/lsp_conformance.py \
            --cmd "'$LINK' lsp" --root "$WORK" >"$WORK/conf-link.log" 2>&1; then
        ok "a symlink to the launcher resolves and starts lsp"
    else
        bad "a symlink to the launcher resolves and starts lsp (see below)"
        cat "$WORK/conf-link.log"
    fi
else
    bad "symlink test: no python available for the conformance script"
fi

echo "RESULT: $pass passed, $fail failed"
[ "$fail" -eq 0 ]
