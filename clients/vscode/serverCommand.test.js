"use strict";
// Unit tests for resolveServerCommand. Run with: node --test
// No network and no `npm install` needed (uses only node:test and node:assert).

const test = require("node:test");
const assert = require("node:assert");
const { resolveServerCommand } = require("./serverCommand.js");

// A tiny stand-in for VS Code's WorkspaceConfiguration.
function cfg(values) {
  return { get: (key) => values[key] };
}

test("setting wins over env and default", () => {
  const r = resolveServerCommand(
    cfg({ "re-use.server.command": "/opt/re-use/bin/re-use" }),
    { RE_USE_HOME: "/home/u/re-use" }
  );
  assert.strictEqual(r.command, "/opt/re-use/bin/re-use");
  assert.deepStrictEqual(r.args, ["lsp"]);
});

test("env RE_USE_HOME is the fallback when no setting", () => {
  const r = resolveServerCommand(cfg({}), { RE_USE_HOME: "/home/u/re-use" });
  assert.strictEqual(r.command, "/home/u/re-use/bin/re-use");
  assert.deepStrictEqual(r.args, ["lsp"]);
});

test("env RE_USE_HOME with a trailing slash joins cleanly", () => {
  const r = resolveServerCommand(cfg({}), { RE_USE_HOME: "/home/u/re-use/" });
  assert.strictEqual(r.command, "/home/u/re-use/bin/re-use");
});

test("default is the bare 're-use' when nothing is set", () => {
  const r = resolveServerCommand(cfg({}), {});
  assert.strictEqual(r.command, "re-use");
  assert.deepStrictEqual(r.args, ["lsp"]);
});

test("empty / blank setting is treated as unset", () => {
  const empty = resolveServerCommand(cfg({ "re-use.server.command": "" }), {});
  assert.strictEqual(empty.command, "re-use");

  const blank = resolveServerCommand(cfg({ "re-use.server.command": "   " }), {});
  assert.strictEqual(blank.command, "re-use");

  const blankWithEnv = resolveServerCommand(
    cfg({ "re-use.server.command": "" }),
    { RE_USE_HOME: "/x" }
  );
  assert.strictEqual(blankWithEnv.command, "/x/bin/re-use");
});

test("arguments from the setting are preserved unchanged", () => {
  const r = resolveServerCommand(
    cfg({ "re-use.server.args": ["lsp", "--stdio", "--verbose"] }),
    {}
  );
  assert.deepStrictEqual(r.args, ["lsp", "--stdio", "--verbose"]);
});

test("a non-array args setting falls back to the default", () => {
  const r = resolveServerCommand(cfg({ "re-use.server.args": "lsp" }), {});
  assert.deepStrictEqual(r.args, ["lsp"]);
});

test("works with a plain object config (not just get())", () => {
  const r = resolveServerCommand(
    { "re-use.server.command": "re-use", "re-use.server.args": ["lsp"] },
    {}
  );
  assert.strictEqual(r.command, "re-use");
  assert.deepStrictEqual(r.args, ["lsp"]);
});

test("the returned args array is a copy (caller cannot mutate internals)", () => {
  const given = ["lsp"];
  const r = resolveServerCommand(cfg({ "re-use.server.args": given }), {});
  r.args.push("mutated");
  assert.deepStrictEqual(given, ["lsp"]);
});
