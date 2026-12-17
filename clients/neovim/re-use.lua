-- re-use.lua - Neovim client for the USE language server.
--
-- Thin client: it only starts `re-use lsp` over stdio and attaches it to the
-- `use` and `soil` filetypes. No language logic lives here.
--
-- Two forms are provided; use whichever matches your Neovim:
--   * setup()           - Neovim 0.11+ native vim.lsp.config / vim.lsp.enable
--   * setup_lspconfig() - the nvim-lspconfig form (older or if you prefer it)
--
-- The server command and arguments are configurable. By default the launcher
-- `re-use` is taken from the PATH (or $RE_USE_HOME/bin/re-use if RE_USE_HOME is
-- set) and started as `re-use lsp`.
--
-- Filetype detection for *.use and *.soil is in ftdetect/use.lua.
-- Workspace root markers: `.re-use` or `.git`. A script's model is named by its
-- `-- use-model:` header (see docs/clients.md).

local M = {}

-- Resolve the launcher command: $RE_USE_HOME/bin/re-use if set, else `re-use`.
local function default_cmd()
  local home = vim.env.RE_USE_HOME
  if home and #home > 0 then
    local sep = package.config:sub(1, 1) -- "/" on unix, "\\" on windows
    return { home .. sep .. "bin" .. sep .. "re-use", "lsp" }
  end
  return { "re-use", "lsp" }
end

local root_markers = { ".re-use", ".git" }

-- Neovim 0.11+ native LSP form.
-- opts.cmd (table) overrides the launch command, e.g. { "re-use", "lsp" }.
function M.setup(opts)
  opts = opts or {}
  local cmd = opts.cmd or default_cmd()

  vim.lsp.config["re-use"] = {
    cmd = cmd,
    filetypes = { "use", "soil" },
    root_markers = root_markers,
  }
  vim.lsp.enable("re-use")
end

-- nvim-lspconfig form. Call after requiring lspconfig's configs table.
-- opts.cmd (table) overrides the launch command.
function M.setup_lspconfig(opts)
  opts = opts or {}
  local cmd = opts.cmd or default_cmd()

  local ok, configs = pcall(require, "lspconfig.configs")
  local lspconfig_ok, lspconfig = pcall(require, "lspconfig")
  if not (ok and lspconfig_ok) then
    vim.notify("re-use: nvim-lspconfig not found; use M.setup() instead", vim.log.levels.WARN)
    return
  end

  if not configs["re_use"] then
    configs["re_use"] = {
      default_config = {
        cmd = cmd,
        filetypes = { "use", "soil" },
        root_dir = lspconfig.util.root_pattern(unpack(root_markers)),
        single_file_support = true,
      },
    }
  end
  lspconfig["re_use"].setup(opts.lspconfig or {})
end

return M
