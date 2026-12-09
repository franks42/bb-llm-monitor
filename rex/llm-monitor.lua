-- bb-llm-monitor: Rex action `llm_monitor`.
-- Loaded from ~/.config/rex/init.lua with
--   dofile(".../bb-llm-monitor/rex/llm-monitor.lua").setup{ key = nil }
-- Finds a pane labelled "llm-monitor" in this session and focuses it;
-- otherwise splits the focused pane and runs the monitor below it.
-- The monitor itself knows nothing about Rex.

local M = {}

local LABEL = "llm-monitor"
local SHELL = "com.superlogical.terminal.shell"
local DEFAULT_ROOT = os.getenv("HOME") .. "/Development/bb-llm-monitor"

local function find_monitor(ctx)
  local listed = rex.session.list_blocks{ session_id = ctx.session_id }
  if type(listed) ~= "table" or type(listed.blocks) ~= "table" then return nil end
  for _, block in ipairs(listed.blocks) do
    if block.label == LABEL then return block.block_id end
  end
  return nil
end

function M.setup(opts)
  opts = opts or {}
  local bb = opts.bb or "/opt/homebrew/bin/bb"
  local root = opts.root or DEFAULT_ROOT

  rex.action{
    name = "llm_monitor",
    title = "LLM Monitor: Show",
    description = "Show the oMLX / machine-health monitor: focus it if it is open, else split it in below this pane.",
    category = "LLM Monitor",
    keywords = "llm monitor omlx tok/s memory thermal gpu",
    args = { ratio = "number?", command = "string?" },
    run = function(ctx, args)
      args = args or {}
      local existing = find_monitor(ctx)
      if existing ~= nil then
        rex.session.focus_block{ block_id = existing }
        return
      end
      local command = { bb, "--config", root .. "/bb.edn", "tty" }
      if args.command ~= nil and args.command ~= "" then
        command = { "sh", "-c", args.command }   -- for testing the placement
      end
      local layout = { block = { flavor = SHELL, label = LABEL,
                                 options = { command = command, cwd = root } } }
      if ctx.block_id == nil then
        local _, err = rex.session.new_window{ label = LABEL, layout = layout, focus = false }
        if err ~= nil then error("llm-monitor: couldn't open a tab: " .. tostring(err), 0) end
        return
      end
      local _, err = rex.session.new_split{
        anchor_id = ctx.block_id,
        direction = "vertical",
        side = "after",
        ratio = args.ratio or 0.25,  -- 0..1; meant as the monitor pane's share
        focus = false,
        layout = layout,
      }
      if err ~= nil then error("llm-monitor: couldn't open a pane: " .. tostring(err), 0) end
    end,
  }

  if opts.key ~= nil then rex.bind(opts.key, "llm_monitor") end
end

return M
