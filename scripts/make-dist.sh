#!/usr/bin/env bash
# make-dist.sh - assemble a self-contained re-use distribution from the built jars.
#
# Produces:
#   dist/re-use-<version>/
#     bin/re-use           (POSIX launcher)
#     bin/re-use.cmd       (Windows launcher)
#     lib/use-lsp.jar      (shaded language server)
#     lib/use-mcp-java.jar (shaded MCP server)
#     lib/re-use.properties (version + embedded USE version, read by `re-use version`)
#     README.md
#     LICENSE
#   dist/re-use-<version>.tar.gz
#
# It never copies USE jars or USE examples into the repository: the jars it
# packages are the project's own shaded artifacts (which embed USE core, as the
# build already does). `dist/` is git-ignored.
#
# Run `mvn -o -q package` first so the jars exist. This script does not build.
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"

# ---- version: project version from the root pom, USE version from its property ----
pom_prop() {
    # $1: XML element name; prints the text of the first matching element in pom.xml
    sed -n "s:.*<$1>\\(.*\\)</$1>.*:\\1:p" pom.xml | head -n 1
}

VERSION="$(pom_prop version)"
USE_VERSION="$(pom_prop use.core.version)"
if [ -z "$VERSION" ]; then
    echo "make-dist: could not read <version> from pom.xml" >&2
    exit 1
fi
if [ -z "$USE_VERSION" ]; then
    USE_VERSION="unknown"
fi

LSP_JAR="use-lsp/target/use-lsp.jar"
MCP_JAR="java/target/use-mcp-java.jar"
for jar in "$LSP_JAR" "$MCP_JAR"; do
    if [ ! -f "$jar" ]; then
        echo "make-dist: $jar not found; run 'mvn -o -q package' first" >&2
        exit 1
    fi
done

DIST_NAME="re-use-$VERSION"
DIST_DIR="dist/$DIST_NAME"

rm -rf "$DIST_DIR"
mkdir -p "$DIST_DIR/bin" "$DIST_DIR/lib"

cp bin/re-use "$DIST_DIR/bin/re-use"
cp bin/re-use.cmd "$DIST_DIR/bin/re-use.cmd"
chmod +x "$DIST_DIR/bin/re-use"

cp "$LSP_JAR" "$DIST_DIR/lib/use-lsp.jar"
cp "$MCP_JAR" "$DIST_DIR/lib/use-mcp-java.jar"

# Version metadata read by `re-use version`.
cat > "$DIST_DIR/lib/re-use.properties" <<EOF
version=$VERSION
use.version=$USE_VERSION
EOF

# README for the distribution.
cat > "$DIST_DIR/README.md" <<EOF
# re-use $VERSION

A self-contained distribution of the USE tools launcher.

\`bin/re-use\` starts either the USE **language server** (\`re-use lsp\`) or the
USE **MCP server** (\`re-use mcp\`) over stdio, using the jars in \`lib/\`.
Requires **Java 21 or later** on the PATH (or set \`RE_USE_JAVA\` / \`JAVA_HOME\`).

\`\`\`
bin/re-use version   # print this version and the embedded USE version
bin/re-use help      # usage
bin/re-use lsp       # language server over stdio (for an editor LSP client)
bin/re-use mcp       # MCP server over stdio (for an MCP client)
\`\`\`

Embeds USE $USE_VERSION. See the project repository for client integrations
(VS Code, Neovim, Emacs, Eclipse) and the conformance script.
EOF

# LICENSE: copy the repository LICENSE if present; otherwise a short note.
if [ -f LICENSE ]; then
    cp LICENSE "$DIST_DIR/LICENSE"
else
    cat > "$DIST_DIR/LICENSE" <<'EOF'
Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
See https://www.gnu.org/licenses/gpl-3.0.txt for the full licence text.
EOF
fi

# ---- tarball ----
TARBALL="dist/$DIST_NAME.tar.gz"
rm -f "$TARBALL"
tar -czf "$TARBALL" -C dist "$DIST_NAME"

echo "make-dist: built $DIST_DIR and $TARBALL (re-use $VERSION, USE $USE_VERSION)"
