-- bb-llm-monitor: Rex action `llm_monitor`.
-- Loaded from ~/.config/rex/init.lua with
--   dofile(".../bb-llm-monitor/rex/llm-monitor.lua").setup{ key = nil }
-- Finds a pane labelled "llm-monitor" in this session and focuses it; if the
-- monitor there has exited (e.g. Rex restored the pane as a plain shell),
-- starts it again in that pane. Otherwise splits the focused pane and runs
-- the monitor below it.
-- The monitor itself knows nothing about Rex.

local M = {}

local LABEL = "llm-monitor"
local SHELL = "com.superlogical.terminal.shell"
local DEFAULT_ROOT = os.getenv("HOME") .. "/Development/bb-llm-monitor"
-- Actions don't get Rex's own folder on PATH, so name the rex CLI in full.
local DEFAULT_REX = os.getenv("HOME")
  .. "/Library/Application Support/com.superlogical.rex/RexServer/Versions/Current/Rex Server.app/Contents/MacOS/rex"

-- True when the pane's foreground program is not the monitor (bb).
local function monitor_gone(ctx, block_id)
  local p = rex.call("block.method", { session_id = ctx.session_id, block_id = block_id, method = "process" })
  local fg = type(p) == "table" and p.foreground or nil
  return fg == nil or fg.name ~= "bb"
end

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
  local rexbin = opts.rex or DEFAULT_REX

  rex.action{
    name = "llm_monitor",
    title = "LLM Monitor: Show",
    description = "Show the oMLX / machine-health monitor: focus it if it is open, else split it in below this pane.",
    category = "LLM Monitor",
    keywords = "llm monitor omlx tok/s memory thermal gpu",
    args = { ratio = "number?", command = "string?" },
    run = function(ctx, args)
      args = args or {}
      local command = { bb, "--config", root .. "/bb.edn", "tty" }
      local existing = find_monitor(ctx)
      if existing ~= nil then
        if monitor_gone(ctx, existing) then
          -- Type the command at the pane's shell prompt (rex send, then Enter).
          -- Detached, as the leaf plugin does: an action shouldn't wait on rex itself.
          local line = table.concat(command, " ")
          local _, err = rex.exec.start({ "sh", "-c", '"$3" send -b "$1" "$2" && "$3" send-key -b "$1" enter',
                                          "llm-monitor", existing, line, rexbin },
                                        { env = { REX_SESSION = ctx.session_id or "" }, detach = true })
          if err ~= nil then error("llm-monitor: couldn't restart the monitor: " .. tostring(err), 0) end
        end
        rex.session.focus_block{ block_id = existing }
        return
      end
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
