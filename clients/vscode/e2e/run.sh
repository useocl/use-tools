#!/usr/bin/env bash
# Run the extension-host test in a headless VS Code (virtual display), against a built dist.
#   clients/vscode/e2e/run.sh [DIST_DIR]      (default: the newest dist/re-use-*/)
# Needs: VS Code (the `code` install), xvfb-run, Node, and `npm install` done in clients/vscode.
set -euo pipefail
here="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
repo="$(cd "$here/../.." && pwd)"
dist="${1:-$(ls -d "$repo"/dist/re-use-*/ | head -1)}"
dist="$(cd "$dist" && pwd)"
tmp="$(mktemp -d)"
trap 'rm -rf "$tmp"' EXIT
ws="$tmp/ws"; mkdir -p "$ws/.vscode"
: > "$ws/.re-use"
printf '{ "re-use.server.command": "%s/bin/re-use", "re-use.server.args": ["lsp"], "security.workspace.trust.enabled": false, "update.mode": "none", "telemetry.telemetryLevel": "off" }\n' "$dist" > "$ws/.vscode/settings.json"
cat > "$ws/bank.use" <<'EOT'
model Bank

class Account
  attributes
    balance : Integer init = 0
    limit : Integer init = 100
end

constraints
  context Account inv notOverLimit: self.balance <= self.limit
EOT
printf "!new Account('a'\n!a.balance := \n" > "$ws/broken.soil"
printf -- "-- use-model: bank.use\n!new Account('a')\n!a.balance := 150\n!a.balance := 50\n" > "$ws/live.soil"
code_bin="${CODE_BIN:-/usr/share/code/code}"
export RE_USE_TEST_WORKSPACE="$ws"
log="${RE_USE_TEST_LOG:-$tmp/vscode.log}"
timeout "${TEST_TIMEOUT:-240}" xvfb-run -a "$code_bin" --no-sandbox --disable-gpu --disable-workspace-trust \
  --user-data-dir "$tmp/user" --extensions-dir "$tmp/ext" \
  --extensionDevelopmentPath="$here" --extensionTestsPath="$here/e2e/suite/index.js" \
  "$ws" > "$log" 2>&1 || true
grep -E '^(ok|FAIL) |checks, ' "$log" || true
if grep -qE '[0-9]+ checks, 0 failed' "$log"; then exit 0; fi
echo "e2e: the extension-host test did not report success (log: $log)" >&2
cp "$log" "${RE_USE_TEST_LOG:-/tmp/re-use-vscode-e2e.log}" 2>/dev/null || true
exit 1
