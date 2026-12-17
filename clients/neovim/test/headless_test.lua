-- Headless Neovim test of the re-use client against a real `re-use lsp`.
--
-- Run from the repository root (needs Neovim 0.11+ and a built distribution):
--   RE_USE_HOME=dist/re-use-<version> nvim --headless -u NONE -l clients/neovim/test/headless_test.lua
-- Exit code 0 only when every check passed.

vim.cmd("filetype on")
local here = debug.getinfo(1, "S").source:sub(2):match("(.*)/test/[^/]*$") -- clients/neovim
dofile(here .. "/ftdetect/use.lua")
local client_mod = dofile(here .. "/re-use.lua")

local failures, checks = 0, 0
local function check(name, ok, detail)
  checks = checks + 1
  if ok then
    print("ok    " .. name)
  else
    failures = failures + 1
    print("FAIL  " .. name .. (detail and (" - " .. tostring(detail)) or ""))
  end
end

local function finish()
  print(string.format("%d checks, %d failed", checks, failures))
  vim.cmd("silent! qa!")
  os.exit(failures == 0 and 0 or 1)
end

-- workspace
local dir = vim.fn.tempname()
vim.fn.mkdir(dir, "p")
local function write(name, lines)
  local f = assert(io.open(dir .. "/" .. name, "w"))
  f:write(table.concat(lines, "\n") .. "\n")
  f:close()
end
write(".re-use", { "" })
write("bank.use", {
  "model Bank", "", "class Account", "  attributes", "    balance : Integer init = 0",
  "    limit : Integer init = 100", "end", "", "constraints",
  "  context Account inv notOverLimit: self.balance <= self.limit",
})
write("broken.soil", { "!new Account('a'", "!a.balance := " })
write("live.soil", {
  "-- use-model: bank.use", "!new Account('a')", "!a.balance := 150", "!a.balance := 50",
})

client_mod.setup()

-- 1. filetypes
vim.cmd("edit " .. dir .. "/broken.soil")
check("soil filetype detected", vim.bo.filetype == "soil", vim.bo.filetype)

-- 2. client attaches
local attached = vim.wait(15000, function() return #vim.lsp.get_clients({ bufnr = 0, name = "re-use" }) > 0 end, 100)
check("re-use client attached to the .soil buffer", attached)

-- 3. diagnostics for the syntax error
local got = vim.wait(15000, function() return #vim.diagnostic.get(0) > 0 end, 100)
local d = vim.diagnostic.get(0)
check("syntax error diagnostics arrive", got and #d > 0)
check("syntax error is an Error", got and d[1].severity == vim.diagnostic.severity.ERROR)

-- 4. .use buffer: outline, hover, completion
vim.cmd("edit " .. dir .. "/bank.use")
check("use filetype detected", vim.bo.filetype == "use", vim.bo.filetype)
vim.wait(15000, function() return #vim.lsp.get_clients({ bufnr = 0, name = "re-use" }) > 0 end, 100)
local bufnr = vim.api.nvim_get_current_buf()
local function request(method, params)
  local res = vim.lsp.buf_request_sync(bufnr, method, params, 10000)
  for _, r in pairs(res or {}) do
    if r.result ~= nil then return r.result end
  end
  return nil
end
local uri = vim.uri_from_bufnr(bufnr)

local syms = request("textDocument/documentSymbol", { textDocument = { uri = uri } })
check("outline has the model and class", syms ~= nil and syms[1] ~= nil and syms[1].name == "Bank"
  and syms[1].children ~= nil and syms[1].children[1].name == "Account")

local h = request("textDocument/hover", { textDocument = { uri = uri }, position = { line = 4, character = 6 } })
check("hover on an attribute shows its type", h ~= nil and tostring(h.contents.value):find("balance : Integer", 1, true) ~= nil)

local comp = request("textDocument/completion", { textDocument = { uri = uri },
  position = { line = 9, character = #"  context Account inv notOverLimit: self." } })
local items = comp and (comp.items or comp) or {}
local labels = {}
for _, it in ipairs(items) do labels[it.label] = true end
check("completion after self. offers the attributes", labels["balance"] and labels["limit"])

-- 5. live invariant diagnostics on save
vim.cmd("edit " .. dir .. "/live.soil")
vim.wait(15000, function() return #vim.lsp.get_clients({ bufnr = 0, name = "re-use" }) > 0 end, 100)
vim.cmd("write")
local live = vim.wait(20000, function()
  for _, x in ipairs(vim.diagnostic.get(0)) do
    if x.message:find("violates", 1, true) then return true end
  end
  return false
end, 100)
check("saving a script gives live 'violates' diagnostics", live)
local on_line_3 = false
for _, x in ipairs(vim.diagnostic.get(0)) do
  if x.message:find("notOverLimit", 1, true) and x.lnum == 2 then on_line_3 = true end
end
check("the violation sits on the statement that caused it", on_line_3)

finish()
