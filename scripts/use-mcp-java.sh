#!/usr/bin/env bash
# Launch the Java use-mcp server from the worktree jar (used as USE_MCP_CMD in tests).
exec java -Djava.awt.headless=true -jar "$(cd "$(dirname "$0")/.." && pwd)/java/target/use-mcp-java.jar" "$@"
