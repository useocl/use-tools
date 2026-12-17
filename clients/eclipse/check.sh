#!/usr/bin/env bash
# check.sh - compile and validate the Re-USE Eclipse (LSP4E) client skeleton.
#
# No Eclipse run is possible here (see README). This script verifies the
# server-independent, statically checkable parts:
#   1. the two plug-in Java classes compile with `javac --release 21` against
#      the Eclipse SDK jars;
#   2. the descriptors are well-formed and consistent: plugin.xml is valid XML,
#      every extension point id it uses is declared by an SDK bundle, the
#      MANIFEST.MF parses, and the class named in plugin.xml is compiled;
#   3. the JUnit-free LauncherResolver test passes;
#   4. with --self-test, two deliberate mutations are both reported.
#
# Usage:
#   bash clients/eclipse/check.sh            # compile + validate + test
#   bash clients/eclipse/check.sh --self-test  # also run the mutation checks
#
# Environment:
#   ECLIPSE_PLUGINS  directory of unpacked Eclipse SDK plugin jars
#                    (default: $ECLIPSE_HOME/plugins)

set -u

HERE="$(cd "$(dirname "$0")" && pwd)"
BUNDLE="$HERE/au.dev.reuse.eclipse"
SRC="$BUNDLE/src"
TESTSRC="$HERE/test"
PLUGIN_XML="$BUNDLE/plugin.xml"
MANIFEST="$BUNDLE/META-INF/MANIFEST.MF"
ECLIPSE_PLUGINS="${ECLIPSE_PLUGINS:-${ECLIPSE_HOME:-}/plugins}"

# Compiled output and scratch all live under this (git-ignored) directory.
WORK="$HERE/.check-work"
BIN="$WORK/bin"
TESTBIN="$WORK/test-bin"

# A test timeout wrapper: every compile/test step is capped at 30 seconds.
TIMEOUT=30
run() { timeout "$TIMEOUT" "$@"; }

FAIL=0
note() { printf '%s\n' "$*"; }
ok()   { printf 'ok   %s\n' "$*"; }
bad()  { printf 'FAIL %s\n' "$*"; FAIL=1; }

cleanup() { rm -rf "$WORK"; }
trap cleanup EXIT

# --- 0. SDK directory present? -------------------------------------------
if [ ! -d "$ECLIPSE_PLUGINS" ]; then
  note "error: Eclipse SDK plugins directory not found: $ECLIPSE_PLUGINS"
  note "       set ECLIPSE_PLUGINS to the unpacked SDK's plugins/ directory"
  exit 1
fi

# Build the compile classpath by globbing the required jars. The first list is
# the one named in the task; core.resources is also needed (ResourcesPlugin)
# and ui.workbench provides ScopedPreferenceStore.
jar_glob() {
  # Echo the first jar matching the given prefix, or nothing.
  local prefix="$1"
  local f
  for f in "$ECLIPSE_PLUGINS/$prefix"_*.jar; do
    if [ -e "$f" ]; then printf '%s\n' "$f"; return 0; fi
  done
  return 0
}

CP=""
for prefix in \
    org.eclipse.lsp4e \
    org.eclipse.lsp4j \
    org.eclipse.lsp4j.jsonrpc \
    org.eclipse.core.runtime \
    org.eclipse.osgi \
    org.eclipse.equinox.common \
    org.eclipse.core.contenttype \
    org.eclipse.jface.text \
    org.eclipse.ui.workbench \
    org.eclipse.core.resources \
    org.eclipse.core.jobs \
    org.eclipse.jface \
    org.eclipse.core.commands \
    org.eclipse.equinox.preferences \
    org.eclipse.equinox.registry ; do
  jar="$(jar_glob "$prefix")"
  if [ -z "$jar" ]; then
    note "error: required SDK jar not found for prefix: $prefix"
    exit 1
  fi
  CP="${CP:+$CP:}$jar"
done

# --- 1. Compile the two plug-in classes -----------------------------------
compile_plugin() {
  local src_root="$1" out="$2"
  rm -rf "$out"; mkdir -p "$out"
  run javac --release 21 -cp "$CP" -d "$out" \
    "$src_root/dev/usemcp/reuse/eclipse/LauncherResolver.java" \
    "$src_root/dev/usemcp/reuse/eclipse/ReUseStreamConnectionProvider.java"
}

if compile_plugin "$SRC" "$BIN"; then
  ok "compiles the two plug-in classes with javac --release 21"
else
  bad "compilation of the plug-in classes failed"
fi

# --- 2a. plugin.xml is well-formed XML ------------------------------------
if run python3 -c "import sys,xml.dom.minidom as m; m.parse(sys.argv[1])" "$PLUGIN_XML" >/dev/null 2>&1; then
  ok "plugin.xml is well-formed XML"
else
  bad "plugin.xml is not well-formed XML"
fi

# --- 2b. every extension point id used is declared by an SDK bundle -------
# Collect the point ids from our plugin.xml.
USED_POINTS="$(run python3 -c '
import sys, xml.dom.minidom as m
doc = m.parse(sys.argv[1])
ids = []
for e in doc.getElementsByTagName("extension"):
    pid = e.getAttribute("point")
    if pid:
        ids.append(pid)
print("\n".join(sorted(set(ids))))
' "$PLUGIN_XML")"

# A point id is <bundle-symbolic-name>.<declared-point-id>. For each used id,
# find the longest bundle prefix that names an SDK jar/dir, extract that
# bundle's plugin.xml, and confirm it declares the remaining short id.
point_declared() {
  local full="$1"
  local prefix short jar xml rc
  # Try successively shorter dotted prefixes as the bundle name.
  local parts="$full"
  while [ -n "$parts" ] && printf '%s' "$parts" | grep -q '\.'; do
    short="${full#${parts}.}"
    prefix="$parts"
    # Locate the bundle: either <prefix>_<version>.jar or a directory.
    jar=""
    for f in "$ECLIPSE_PLUGINS/$prefix"_*.jar; do
      if [ -e "$f" ]; then jar="$f"; break; fi
    done
    if [ -n "$jar" ]; then
      if unzip -p "$jar" plugin.xml 2>/dev/null \
           | grep -q "extension-point[^>]*id=\"$short\""; then
        return 0
      fi
    fi
    for d in "$ECLIPSE_PLUGINS/$prefix"_*/; do
      if [ -f "${d}plugin.xml" ]; then
        if grep -q "extension-point[^>]*id=\"$short\"" "${d}plugin.xml"; then
          return 0
        fi
      fi
    done
    # Shorten the candidate bundle prefix by one dotted segment and retry.
    parts="${parts%.*}"
  done
  return 1
}

POINTS_OK=1
for pid in $USED_POINTS; do
  if point_declared "$pid"; then
    ok "extension point declared in SDK: $pid"
  else
    bad "extension point id not found in any SDK bundle: $pid"
    POINTS_OK=0
  fi
done

# --- 2c. MANIFEST.MF parses: line length and required keys ----------------
manifest_ok() {
  run python3 - "$MANIFEST" <<'PY'
import sys
path = sys.argv[1]
with open(path, "rb") as fh:
    raw = fh.read()
lines = raw.split(b"\n")
# Strip a single trailing empty line from the final newline.
if lines and lines[-1] == b"":
    lines = lines[:-1]
errors = []
keys = set()
for i, line in enumerate(lines):
    stripped = line.rstrip(b"\r")
    if len(stripped) > 72:
        errors.append(f"line {i+1} exceeds 72 bytes ({len(stripped)})")
    if stripped.startswith(b" "):
        continue  # continuation line
    if b":" in stripped:
        keys.add(stripped.split(b":", 1)[0].decode("ascii", "replace"))
required = ["Bundle-SymbolicName", "Bundle-Version", "Require-Bundle",
            "Bundle-RequiredExecutionEnvironment", "Manifest-Version"]
for key in required:
    if key not in keys:
        errors.append(f"missing required key: {key}")
if errors:
    for e in errors:
        print("manifest:", e, file=sys.stderr)
    sys.exit(1)
sys.exit(0)
PY
}

if manifest_ok; then
  ok "MANIFEST.MF parses (line length and required keys)"
else
  bad "MANIFEST.MF is malformed or missing required keys"
fi

# --- 2d. the class named in plugin.xml is compiled ------------------------
CLASS_NAME="$(run python3 -c '
import sys, xml.dom.minidom as m
doc = m.parse(sys.argv[1])
for e in doc.getElementsByTagName("server"):
    c = e.getAttribute("class")
    if c:
        print(c); break
' "$PLUGIN_XML")"

class_compiled() {
  local name="$1" out="$2"
  local rel="${name//.//}.class"
  [ -f "$out/$rel" ]
}

if [ -n "$CLASS_NAME" ] && class_compiled "$CLASS_NAME" "$BIN"; then
  ok "class named in plugin.xml is compiled: $CLASS_NAME"
else
  bad "class named in plugin.xml is not compiled: ${CLASS_NAME:-<none>}"
fi

# --- 3. JUnit-free LauncherResolver test ----------------------------------
run_resolver_test() {
  local plugin_bin="$1"
  rm -rf "$TESTBIN"; mkdir -p "$TESTBIN"
  if ! run javac --release 21 -cp "$plugin_bin" -d "$TESTBIN" \
       "$TESTSRC/LauncherResolverTest.java"; then
    return 2
  fi
  run java -cp "$TESTBIN:$plugin_bin" LauncherResolverTest
}

if run_resolver_test "$BIN"; then
  ok "LauncherResolver test passes"
else
  bad "LauncherResolver test failed"
fi

# --- 4. Self-test: two mutations must both be reported --------------------
if [ "${1:-}" = "--self-test" ]; then
  note "--- self-test: deliberate mutations ---"

  # Mutation A: rename the class in a copy of plugin.xml; the "class compiled"
  # check must then fail (the named class is not in the compiled output).
  MUT_XML="$WORK/mutant-plugin.xml"
  mkdir -p "$WORK"
  sed 's/ReUseStreamConnectionProvider/ReUseStreamConnectionProviderX/' \
      "$PLUGIN_XML" > "$MUT_XML"
  MUT_CLASS="$(run python3 -c '
import sys, xml.dom.minidom as m
doc = m.parse(sys.argv[1])
for e in doc.getElementsByTagName("server"):
    c = e.getAttribute("class")
    if c:
        print(c); break
' "$MUT_XML")"
  if [ -n "$MUT_CLASS" ] && class_compiled "$MUT_CLASS" "$BIN"; then
    bad "self-test A: renamed class was wrongly reported as compiled"
  else
    ok "self-test A: renamed plugin.xml class detected as missing ($MUT_CLASS)"
  fi

  # Mutation B: a resolver copy that ignores the command setting. The resolver
  # test must then fail (the "setting wins" assertion breaks).
  MUT_SRC="$WORK/mut-src"
  MUT_BIN="$WORK/mut-bin"
  mkdir -p "$MUT_SRC/dev/usemcp/reuse/eclipse"
  cp "$SRC/dev/usemcp/reuse/eclipse/ReUseStreamConnectionProvider.java" \
     "$MUT_SRC/dev/usemcp/reuse/eclipse/"
  # Ignore the setting: force the command branch to skip the setting.
  sed 's/if (isSet(commandSetting)) {/if (false \&\& isSet(commandSetting)) {/' \
      "$SRC/dev/usemcp/reuse/eclipse/LauncherResolver.java" \
      > "$MUT_SRC/dev/usemcp/reuse/eclipse/LauncherResolver.java"
  rm -rf "$MUT_BIN"; mkdir -p "$MUT_BIN"
  if run javac --release 21 -cp "$CP" -d "$MUT_BIN" \
       "$MUT_SRC/dev/usemcp/reuse/eclipse/LauncherResolver.java" \
       "$MUT_SRC/dev/usemcp/reuse/eclipse/ReUseStreamConnectionProvider.java" >/dev/null 2>&1; then
    if run_resolver_test "$MUT_BIN" >/dev/null 2>&1; then
      bad "self-test B: resolver that ignores the setting still passed the test"
    else
      ok "self-test B: resolver that ignores the setting is detected by the test"
    fi
  else
    bad "self-test B: could not compile the mutated resolver"
  fi
fi

# --- summary --------------------------------------------------------------
if [ "$FAIL" -ne 0 ]; then
  note "RESULT: FAIL"
  exit 1
fi
note "RESULT: ok"
exit 0
