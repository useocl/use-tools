# Registering the Java USE MCP server

The server is a self-contained shaded jar started as `java -jar use-mcp-java.jar`. Build it
first (see [../java/README.md](../java/README.md)) so that `java/target/use-mcp-java.jar`
exists, and verify the environment with:

    java -jar java/target/use-mcp-java.jar doctor

Use the **absolute path** to the jar in the configurations below (replace
`/path/to/use-tools` with the absolute path to your checkout). The examples set the three
settings (`USE_MCP_ROOTS`, `USE_MCP_RUN_DIR`, `USE_MCP_TIMEOUT`); all are optional and
have defaults (see [../java/README.md](../java/README.md)).

## Claude Code

Register the server with `claude mcp add`. The `--` separates Claude's flags from the
command Claude will launch:

    claude mcp add use \
      --env USE_MCP_ROOTS=/path/to/use-tools \
      --env USE_MCP_TIMEOUT=120 \
      -- java -jar /path/to/use-tools/java/target/use-mcp-java.jar

Check it is connected:

    claude mcp list

Remove it with:

    claude mcp remove use

## Claude Desktop

Claude Desktop reads an `mcpServers` object from its `claude_desktop_config.json`
(Settings → Developer → Edit Config). Add an entry:

    {
      "mcpServers": {
        "use": {
          "command": "java",
          "args": ["-jar", "/path/to/use-tools/java/target/use-mcp-java.jar"],
          "env": {
            "USE_MCP_ROOTS": "/path/to/use-tools",
            "USE_MCP_TIMEOUT": "120"
          }
        }
      }
    }

Restart Claude Desktop after editing the file. The server appears under the tools/plug
icon once it has started.

## Notes

- `command` must be a `java` on the `PATH` that is Java 21 or newer, or an absolute path
  to one. `doctor` confirms the version.
- `USE_MCP_ROOTS` confines every file the server reads or writes. Set it to the directory
  (or colon-separated directories) that hold your `.use` models and `.soil` scripts.
- Diagnostics go to stderr, which the client collects; only MCP frames go to stdout.
