#!/usr/bin/env node
"use strict";
// check-settings-docs.js - verify the Neovim and Emacs client READMEs document
// the server's settings and their defaults from the ONE published schema
// (use-lsp/src/main/resources/re-use-settings.schema.json), so the snippets
// cannot drift from the server (task L5b).
//
// Usage:
//   node clients/check-settings-docs.js        exit 0 if the docs are in sync,
//                                               1 (with a report) if not
//
// No network, no `npm install`: uses only node:fs and node:path.

const fs = require("node:fs");
const path = require("node:path");

const CLIENTS_DIR = __dirname;
const SCHEMA_PATH = path.resolve(
  CLIENTS_DIR,
  "..",
  "use-lsp",
  "src",
  "main",
  "resources",
  "re-use-settings.schema.json"
);

const READMES = [
  path.join(CLIENTS_DIR, "neovim", "README.md"),
  path.join(CLIENTS_DIR, "emacs", "README.md"),
];

function readSchema() {
  return JSON.parse(fs.readFileSync(SCHEMA_PATH, "utf8"));
}

/** The default value as it is written in the READMEs (JSON literal form). */
function defaultLiteral(spec) {
  return JSON.stringify(spec.default);
}

function check() {
  const schema = readSchema();
  const keys = Object.keys(schema.properties);
  const problems = [];
  for (const readme of READMES) {
    const text = fs.readFileSync(readme, "utf8");
    for (const key of keys) {
      const spec = schema.properties[key];
      // The key must be documented, backtick-quoted.
      if (!text.includes("`" + key + "`")) {
        problems.push(path.basename(path.dirname(readme)) + ": missing setting `" + key + "`");
      }
      // Its default must be documented next to it, backtick-quoted.
      const lit = defaultLiteral(spec);
      if (!text.includes("`" + lit + "`")) {
        problems.push(
          path.basename(path.dirname(readme)) +
            ": missing default `" +
            lit +
            "` for `" +
            key +
            "`"
        );
      }
    }
  }
  return problems;
}

if (require.main === module) {
  const problems = check();
  if (problems.length > 0) {
    process.stderr.write("settings docs are out of date:\n");
    for (const p of problems) {
      process.stderr.write("  - " + p + "\n");
    }
    process.stderr.write(
      "update the client READMEs to match " +
        "use-lsp/src/main/resources/re-use-settings.schema.json\n"
    );
    process.exit(1);
  }
  process.stdout.write("settings docs in sync with the schema\n");
  process.exit(0);
}

module.exports = { check, readSchema, SCHEMA_PATH, READMES };
