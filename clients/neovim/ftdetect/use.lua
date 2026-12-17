-- ftdetect/use.lua - map *.use and *.soil to the `use` and `soil` filetypes.
-- Drop this directory on your Neovim 'runtimepath' (e.g. under a plugin), or
-- source it directly.

vim.filetype.add({
  extension = {
    use = "use",
    soil = "soil",
  },
})
