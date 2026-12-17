"use strict";
// serverCommand.js - resolve how to launch the USE language server.
//
// Pure function, no VS Code API and no I/O, so it can be unit-tested with
// `node --test` (no network, no `npm install`). The extension calls it with the
// workspace configuration and the process environment.
//
// Resolution order for the command:
//   1. the `re-use.server.command` setting, if a non-empty string;
//   2. `$RE_USE_HOME/bin/re-use`, if RE_USE_HOME is set;
//   3. the bare command `re-use` (found on PATH).
//
// We deliberately do NOT hard-code any path into a sibling directory (the FSH
// VS Code client's mistake). The arguments come from `re-use.server.args`
// (default `["lsp"]`) and are passed through unchanged.

/**
 * @param {{get?: function(string): any}|object} config
 *        A settings object. Either a VS Code WorkspaceConfiguration (with a
 *        `get(key)` method) or a plain object keyed by the setting id.
 * @param {Object<string,string>} env  The process environment (e.g. process.env).
 * @returns {{command: string, args: string[]}}
 */
function resolveServerCommand(config, env) {
  env = env || {};
  const get = (key, fallback) => {
    let v;
    if (config && typeof config.get === "function") {
      v = config.get(key);
    } else if (config && Object.prototype.hasOwnProperty.call(config, key)) {
      v = config[key];
    }
    return v === undefined || v === null ? fallback : v;
  };

  // Command: setting wins when it is a non-empty, non-blank string.
  let command;
  const setting = get("re-use.server.command", undefined);
  if (typeof setting === "string" && setting.trim() !== "") {
    command = setting;
  } else if (env.RE_USE_HOME && String(env.RE_USE_HOME).trim() !== "") {
    command = joinPath(env.RE_USE_HOME, "bin", "re-use");
  } else {
    command = "re-use";
  }

  // Args: use the setting if it is an array; otherwise default to ["lsp"].
  const argsSetting = get("re-use.server.args", undefined);
  const args = Array.isArray(argsSetting) ? argsSetting.slice() : ["lsp"];

  return { command, args };
}

/** Join path segments with "/" (the launcher path works on every platform the
 * extension runs the server on; VS Code normalises separators). */
function joinPath(...parts) {
  return parts
    .map((p, i) => (i === 0 ? String(p).replace(/\/+$/, "") : String(p).replace(/^\/+|\/+$/g, "")))
    .join("/");
}

module.exports = { resolveServerCommand };
