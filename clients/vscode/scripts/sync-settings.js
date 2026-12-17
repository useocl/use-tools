#!/usr/bin/env node
"use strict";
// sync-settings.js - generate the VS Code configuration properties for the
// server's settings from the ONE published schema
// (use-lsp/src/main/resources/re-use-settings.schema.json), so the client does
// not declare its own copy and drift (task L5b; mirror of fsh-lsp/core#2).
//
// Usage:
//   node scripts/sync-settings.js            print the generated package.json
//   node scripts/sync-settings.js --write    rewrite package.json in place
//   node scripts/sync-settings.js --check     exit 0 if up to date, 1 if not
//
// No network, no `npm install`: uses only node:fs and node:path.

const fs = require("node:fs");
const path = require("node:path");

const VSCODE_DIR = path.resolve(__dirname, "..");
const PKG_PATH = path.join(VSCODE_DIR, "package.json");
const SCHEMA_PATH = path.resolve(
  VSCODE_DIR,
  "..",
  "..",
  "use-lsp",
  "src",
  "main",
  "resources",
  "re-use-settings.schema.json"
);

// Settings the client owns and the schema does NOT describe (how to launch the
// server, tracing). These are preserved verbatim, ahead of the generated ones.
function clientOwnedProperties() {
  return {
    "re-use.server.command": {
      type: "string",
      default: "re-use",
      description:
        "Command used to launch the USE language server. Empty means use $RE_USE_HOME/bin/re-use if set, otherwise 're-use' on the PATH.",
    },
    "re-use.server.args": {
      type: "array",
      items: { type: "string" },
      default: ["lsp"],
      description:
        "Arguments passed to the server command. The default starts the language server over stdio.",
    },
    "re-use.trace.server": {
      type: "string",
      enum: ["off", "messages", "verbose"],
      default: "off",
      description:
        "Trace the communication between VS Code and the USE language server.",
    },
  };
}

/** Build the one VS Code property from one schema property. */
function propertyFromSchema(key, spec) {
  const out = { type: spec.type };
  if (spec.type === "integer") {
    if (spec.minimum !== undefined) out.minimum = spec.minimum;
    if (spec.maximum !== undefined) out.maximum = spec.maximum;
  }
  out.default = spec.default;
  out.description = spec.description;
  return out;
}

/** The full contributes.configuration object, generated from the schema. */
function buildConfiguration(schema) {
  const properties = clientOwnedProperties();
  const keys = Object.keys(schema.properties);
  for (const key of keys) {
    // VS Code namespaces every setting under the extension id.
    properties["re-use." + key] = propertyFromSchema(key, schema.properties[key]);
  }
  return { title: "USE (re-use)", properties };
}

function readSchema() {
  return JSON.parse(fs.readFileSync(SCHEMA_PATH, "utf8"));
}

function readPackage() {
  return JSON.parse(fs.readFileSync(PKG_PATH, "utf8"));
}

/** Return the package.json object with its configuration section regenerated. */
function regeneratedPackage() {
  const pkg = readPackage();
  const schema = readSchema();
  pkg.contributes = pkg.contributes || {};
  pkg.contributes.configuration = buildConfiguration(schema);
  return pkg;
}

/** Serialise exactly as we want it on disk: 2-space indent, trailing newline. */
function serialize(pkg) {
  return JSON.stringify(pkg, null, 2) + "\n";
}

function main(argv) {
  const mode = argv[2];
  const pkg = regeneratedPackage();
  const text = serialize(pkg);
  if (mode === "--write") {
    fs.writeFileSync(PKG_PATH, text);
    process.stderr.write("wrote " + PKG_PATH + "\n");
    return 0;
  }
  if (mode === "--check") {
    const current = fs.readFileSync(PKG_PATH, "utf8");
    if (current !== text) {
      process.stderr.write(
        "package.json is out of date; run: node scripts/sync-settings.js --write\n"
      );
      return 1;
    }
    return 0;
  }
  process.stdout.write(text);
  return 0;
}

if (require.main === module) {
  process.exit(main(process.argv));
}

module.exports = {
  buildConfiguration,
  regeneratedPackage,
  serialize,
  readSchema,
  SCHEMA_PATH,
  PKG_PATH,
};
