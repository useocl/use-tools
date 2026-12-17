"use strict";
// Extension-host test for the re-use VS Code client, run by test/run.sh inside a real
// (headless) VS Code against a real `re-use lsp`. The test workspace and the launcher path
// come from the environment set by run.sh. Exit status is carried by run()'s promise.
const assert = require("assert");
const path = require("path");
const vscode = require("vscode");

function sleep(ms) { return new Promise((r) => setTimeout(r, ms)); }
async function until(fn, ms, what) {
  const end = Date.now() + ms;
  for (;;) {
    const v = await fn();
    if (v) return v;
    if (Date.now() > end) throw new Error("timed out waiting for " + what);
    await sleep(150);
  }
}

async function run() {
  const ws = process.env.RE_USE_TEST_WORKSPACE;
  assert.ok(ws, "RE_USE_TEST_WORKSPACE is not set");
  const results = [];
  const check = async (name, fn) => {
    try { await fn(); results.push(["ok", name]); console.log("ok    " + name); }
    catch (e) { results.push(["FAIL", name]); console.log("FAIL  " + name + " - " + (e && e.message)); }
  };

  const open = async (name) => {
    const doc = await vscode.workspace.openTextDocument(vscode.Uri.file(path.join(ws, name)));
    await vscode.window.showTextDocument(doc);
    return doc;
  };

  await check("languages are registered for .use and .soil", async () => {
    const langs = await vscode.languages.getLanguages();
    assert.ok(langs.includes("use") && langs.includes("soil"), langs.filter((l) => /use|soil/.test(l)).join());
  });

  let broken;
  await check("syntax error diagnostics arrive (extension activates, server starts)", async () => {
    broken = await open("broken.soil");
    const d = await until(() => { const x = vscode.languages.getDiagnostics(broken.uri); return x.length ? x : null; }, 40000, "diagnostics");
    assert.strictEqual(d[0].severity, vscode.DiagnosticSeverity.Error);
  });

  const model = await open("bank.use");
  await check("outline (document symbols)", async () => {
    const syms = await until(async () => {
      const s = await vscode.commands.executeCommand("vscode.executeDocumentSymbolProvider", model.uri);
      return s && s.length ? s : null;
    }, 20000, "symbols");
    assert.strictEqual(syms[0].name, "Bank");
    assert.strictEqual(syms[0].children[0].name, "Account");
  });

  await check("hover on an attribute shows its type", async () => {
    const h = await vscode.commands.executeCommand("vscode.executeHoverProvider", model.uri, new vscode.Position(4, 6));
    const text = h.map((x) => x.contents.map((c) => (c.value || String(c))).join("\n")).join("\n");
    assert.ok(text.includes("balance : Integer"), text);
  });

  await check("completion after self. offers the attributes", async () => {
    const line = 9;
    const col = "  context Account inv notOverLimit: self.".length;
    const c = await vscode.commands.executeCommand("vscode.executeCompletionItemProvider", model.uri, new vscode.Position(line, col));
    const labels = c.items.map((i) => (typeof i.label === "string" ? i.label : i.label.label));
    assert.ok(labels.includes("balance") && labels.includes("limit"), labels.join());
  });

  await check("saving a script gives live 'violates' diagnostics on the causing statement", async () => {
    const live = await open("live.soil");
    await vscode.commands.executeCommand("workbench.action.files.save");
    const d = await until(() => {
      const x = vscode.languages.getDiagnostics(live.uri).filter((y) => y.message.includes("notOverLimit"));
      return x.length ? x : null;
    }, 30000, "live diagnostics");
    assert.strictEqual(d[0].range.start.line, 2);
  });

  const failed = results.filter((r) => r[0] === "FAIL").length;
  console.log(results.length + " checks, " + failed + " failed");
  if (failed) throw new Error(failed + " check(s) failed");
}

module.exports = { run };
