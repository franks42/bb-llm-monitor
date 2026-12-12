# bb-llm-monitor

Live local-LLM (oMLX) activity and machine health for Apple Silicon Macs, in Babashka.
Read-only: HTTP GETs to oMLX on 127.0.0.1 and read-only macOS commands; no sudo.

Design and decisions: [llm-monitor-design.md](llm-monitor-design.md).

## Setup

- Store the oMLX **main** API key in the Keychain (you are prompted for it):
  `security add-generic-password -s omlx-api-key -a "$USER" -w`
- Optional config: `~/.config/bb-llm-monitor/config.edn` (see `src/llm_monitor/config.clj` for defaults).
- Optional: `brew install macmon` for CPU/GPU/power/temps.
- Rex: `shift+cmd+m` (or `rex do llm_monitor`, or `bin/llm-mon`) opens or focuses the monitor pane; see `rex/llm-monitor.lua`.
  Outside Rex, `bin/llm-mon [ARGS]` runs `bb tty [ARGS]` in the current terminal.

## Use

- `bb once [--url URL]` — one sample as EDN.
- `bb tty [--url URL] [--interval MS] [--record [FILE]] [--json] [--no-graphics]` — full-screen panel with swap activity and recent events; `e` shows more events, `q` quits.
  In terminals with the kitty graphics protocol (Rex, Ghostty) it adds charts below the text.
- `bb record [FILE] [--interval MS] [--json]` — append one sample per tick (EDN, or JSONL for `.jsonl`/`--json`).
  Without FILE: `~/.local/state/bb-llm-monitor/<timestamp>.jsonl`.
- `bb status [--json]` (or `llm-mon status`) — is oMLX busy, how fast, is the Mac swapping or throttled? Reads the
  running monitor's `~/.local/state/bb-llm-monitor/state.json`; without a monitor it takes one sample (no rates).
- `bb events [-n N] [--json]` (or `llm-mon events`) — recent events from the running monitor.
- Only one `tty`/`record` runs at a time (lock in `~/.local/state/bb-llm-monitor/`).
- `bb test` — parser tests against fixtures.
- Rex: `rex do llm_monitor` opens (or focuses) the monitor pane below the current one.
