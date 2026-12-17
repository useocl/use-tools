"use strict";
// extension.js - thin VS Code client for the USE language server.
//
// It does nothing but start `re-use lsp` over stdio and register the client for
// the `use` and `soil` languages. All real work (diagnostics, code lenses) is
// in the server. The command to launch is resolved by the pure function in
// serverCommand.js; there is no hard-coded path to a sibling directory.
//
// This file requires the `vscode` and `vscode-languageclient` modules, which
// are only present when the extension is built and run inside VS Code. It is
// therefore NOT exercised by `node --test` here (see README).

const vscode = require("vscode");
const { LanguageClient, TransportKind } = require("vscode-languageclient/node");
const { resolveServerCommand } = require("./serverCommand.js");

let client;

function activate(context) {
  const config = vscode.workspace.getConfiguration();
  const { command, args } = resolveServerCommand(config, process.env);

  /** @type {import('vscode-languageclient/node').ServerOptions} */
  const serverOptions = {
    command,
    args,
    transport: TransportKind.stdio,
  };

  /** @type {import('vscode-languageclient/node').LanguageClientOptions} */
  const clientOptions = {
    documentSelector: [
      { scheme: "file", language: "use" },
      { scheme: "file", language: "soil" },
    ],
    // The workspace root marker `.re-use` (or `.git`) is handled by VS Code's
    // workspace detection; the server receives it as rootUri on initialize.
  };

  client = new LanguageClient(
    "re-use",
    "USE Language Server",
    serverOptions,
    clientOptions
  );

  context.subscriptions.push({ dispose: () => client && client.stop() });
  client.start();
}

function deactivate() {
  return client ? client.stop() : undefined;
}

module.exports = { activate, deactivate };
