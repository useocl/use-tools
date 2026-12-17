"use strict";
// Tests for the settings sync (task L5b). Run with: node --test
// No network and no `npm install` (uses only node:test, node:assert, node:fs).
//
// These prove the VS Code configuration section is generated from the ONE
// published schema and is NOT out of date, so the client cannot drift from the
// server.

const test = require("node:test");
const assert = require("node:assert");
const fs = require("node:fs");

const sync = require("./scripts/sync-settings.js");

test("package.json configuration is in sync with the schema", () => {
  const current = fs.readFileSync(sync.PKG_PATH, "utf8");
  const regenerated = sync.serialize(sync.regeneratedPackage());
  assert.strictEqual(
    current,
    regenerated,
    "package.json is out of date; run: node scripts/sync-settings.js --write"
  );
});

test("every schema setting is contributed under the re-use namespace", () => {
  const schema = sync.readSchema();
  const pkg = JSON.parse(fs.readFileSync(sync.PKG_PATH, "utf8"));
  const props = pkg.contributes.configuration.properties;
  for (const key of Object.keys(schema.properties)) {
    const vscodeKey = "re-use." + key;
    assert.ok(
      Object.prototype.hasOwnProperty.call(props, vscodeKey),
      "missing contributed setting " + vscodeKey
    );
    const spec = schema.properties[key];
    assert.strictEqual(props[vscodeKey].type, spec.type, vscodeKey + " type");
    assert.deepStrictEqual(
      props[vscodeKey].default,
      spec.default,
      vscodeKey + " default must match the schema"
    );
    if (spec.type === "integer") {
      assert.strictEqual(props[vscodeKey].minimum, spec.minimum, vscodeKey + " minimum");
      assert.strictEqual(props[vscodeKey].maximum, spec.maximum, vscodeKey + " maximum");
    }
  }
});

test("the client-owned launch settings are preserved", () => {
  const pkg = JSON.parse(fs.readFileSync(sync.PKG_PATH, "utf8"));
  const props = pkg.contributes.configuration.properties;
  for (const key of ["re-use.server.command", "re-use.server.args", "re-use.trace.server"]) {
    assert.ok(
      Object.prototype.hasOwnProperty.call(props, key),
      "client-owned setting " + key + " must remain"
    );
  }
});
