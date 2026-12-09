# bb-llm-monitor

Live local-LLM (oMLX) activity and machine health for Apple Silicon Macs, in Babashka.
Read-only: HTTP GETs to oMLX on 127.0.0.1 and read-only macOS commands; no sudo.

Design and decisions: [llm-monitor-design.md](llm-monitor-design.md).

## Setup

- Store the oMLX **main** API key in the Keychain (you are prompted for it):
  `security add-generic-password -s omlx-api-key -a "$USER" -w`
- Optional config: `~/.config/bb-llm-monitor/config.edn` (see `src/llm_monitor/config.clj` for defaults).
- Optional: `brew install macmon` for CPU/GPU/power/temps.
- Rex: `shift+cmd+m` (or `rex do llm_monitor`) opens or focuses the monitor pane; see `rex/llm-monitor.lua`.

## Use

- `bb once [--url URL]` — one sample as EDN.
- `bb test` — parser tests against fixtures.
- Rex: `rex do llm_monitor` opens (or focuses) the monitor pane below the current one.
