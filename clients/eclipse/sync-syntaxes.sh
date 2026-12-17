#!/usr/bin/env bash
# sync-syntaxes.sh - copy the VS Code TextMate grammars into the Eclipse
# bundle so plugin.xml can register them from syntaxes/.
#
# The grammars are owned by the VS Code client (clients/vscode/syntaxes). They
# are copied, never edited here; the generated syntaxes/ directory is
# git-ignored. Run this before building or importing the plugin in Eclipse.
set -euo pipefail

here="$(cd "$(dirname "$0")" && pwd)"
src="$here/../vscode/syntaxes"
dst="$here/au.dev.reuse.eclipse/syntaxes"

mkdir -p "$dst"
cp "$src/use.tmLanguage.json" "$dst/use.tmLanguage.json"
cp "$src/soil.tmLanguage.json" "$dst/soil.tmLanguage.json"
echo "synced grammars into $dst"
