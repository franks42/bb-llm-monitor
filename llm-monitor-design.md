# `bb-llm-monitor` — design and architecture

Owner: Frank (franks42). Location: `~/Development/bb-llm-monitor` (new, local). Written 2026-12-08 as the
hand-off spec (`HANDOFF.md`); now the living design doc: design ideas go in their sections, architecture
decisions in `## Decisions` (dated, one line each, with a short why), unresolved items in §11.

A small Babashka tool that shows **live local-LLM inference and machine health** on Frank's MacBook Pro
M5 Max (128 GB, macOS 27.x) while agents (Swival, Claude Code, …) run against oMLX. It runs alongside them;
it never modifies oMLX, Swival or system settings.

---

## 1. Goals and non-goals

**Goals**
- One-glance terminal panel, refreshed every second: oMLX activity and tok/s, prompt-cache efficiency, model
  memory vs oMLX's ceiling, macOS memory pressure and swap, thermal throttling, CPU/GPU load, power and temps.
- `--record` mode that appends samples to a file, to correlate benchmark speed with heat and memory.
- Later: a browser dashboard (Scittle + Replicant + Web Awesome) fed by server-sent events; possibly Rex/membrane panes.

**Non-goals**
- No sudo / root, no `powermetrics`. No writes to any server or system setting. No network access beyond
  `127.0.0.1`. No external JVM/Clojure deps in phase 1 (Babashka built-ins only).

## 2. Hard rules

- Every server this tool starts binds **127.0.0.1** only (configurable port, never `0.0.0.0` by default).
- The oMLX API key comes from the macOS Keychain, never from argv, never printed, never logged, never written to
  the record file. Redact it in any error output.
- Read-only: only HTTP `GET` to oMLX, only read-only commands (`sysctl -n …`, `vm_stat`, `pmset -g therm`, `macmon`).
- Overhead target: < 1% CPU on average at a 1 s interval. Don't spawn more than one process per source per tick;
  keep `macmon` as one long-running child.
- Every source degrades gracefully: if oMLX is down or `macmon` isn't installed, show "n/a" and keep going.

## 3. Data sources (verify every command and field on the Mac before relying on it)

### 3.1 oMLX `GET /api/status`
- URL: `http://127.0.0.1:8123/api/status` (port configurable; Frank runs 8123), header
  `Authorization: Bearer <key>`.
- Documented in oMLX's code (`omlx/server.py`) as the "Lightweight status endpoint for external tool polling
  (statuslines, scripts)". Fields seen in the code at 0.8.5/main:
  `status, version, uptime_seconds, models_discovered, models_loaded, models_loading, default_model,
  loaded_models, total_requests, active_requests, waiting_requests, total_prompt_tokens,
  total_completion_tokens, total_cached_tokens, cache_efficiency, avg_prefill_tps, avg_generation_tps,
  model_memory_used, model_memory_max (+ _formatted variants), custom_kernels, ane_prefill`.
- `avg_*_tps` are **session averages**. Derive live numbers from deltas between ticks:
  - `gen_tps = Δtotal_completion_tokens / Δt`
  - `prefill_tps = (Δtotal_prompt_tokens − Δtotal_cached_tokens) / Δt` (only meaningful while requests are active;
    totals may update only when a request finishes — verify and label accordingly).
- Capture a real response into `test/fixtures/omlx-status.json` and build parsing against it.
- `/admin/api/activity` (per-model `memory_pressure`, `pressure_level`, prefill progress) needs **admin** auth —
  out of scope for phase 1; note how admin auth works if it's cheap to find out.
- **Findings (2026-12-08, from omlx 0.8.6rc1 source):**
  - Token totals update **only when a request finishes** (`ServerMetrics.record_request_complete`); so
    deltas of `/api/status` totals say what completed, not live speed. Kept as `:completed` in the sample.
  - `/admin/api/activity` accepts the **main** API key as `Authorization: Bearer` (sub keys are refused), or
    no auth when `skip_api_key_verification` is on with a loopback bind. Per model it lists `generating` rows
    (`generated_tokens`, `tokens_per_second` — a recent rate) and `prefilling` rows (`processed`, `total`,
    `speed`, `eta`), plus `memory_pressure`. That is the live source: `:gen-tps` / `:prefill-tps` are sums
    over those rows. Polled each tick as a second in-process GET; if it fails, live rates show n/a.
  - With no key configured in oMLX and a loopback bind, `/api/status` needs no key at all.
  - Two oMLX setups on this Mac (2026-12-08): the Homebrew install (`~/.omlx`, port 8123, main key set — the
    one in the Keychain), and a **dev build** from `~/Development/omlx` (`~/.omlx-dev`, port **8124**, **no
    API key**) — the one actually running. With no main key, `/admin/api/activity` always returns 401 (the
    Bearer check needs a main key), so live tok/s is unavailable on the dev instance unless it gets a key or
    `skip_api_key_verification`. Real idle capture: `test/fixtures/omlx-status.idle.json`.
  - `model_memory_max` moves between polls (65.73 GB, then 65.25 GB): it's the enforcer's dynamic ceiling.
  - **Busy captures (2026-12-09, dev build with skip on, Qwen4-35B-A3B-oQ6e-mtp):** live tok/s works.
    `test/fixtures/omlx-activity.generating.json` (135.7 tok/s), `omlx-activity.prefilling.json` (40,960 of
    45,204 tokens at 3,754 tok/s), `omlx-status.loaded.json`. Recorded run: gen 120–150 tok/s, prefill
    3,750–4,960 tok/s, GPU 60–100%, system power up to ~190 W, thermal nominal throughout. Model load 10 s.
    Prefill `speed` updates per chunk, so it repeats for ~2 ticks.
  - The monitor's HTTP client must be HTTP/1.1: Java's default HTTP/2 client sends `Upgrade: h2c` on plain
    http, and uvicorn prints `WARNING:  Unsupported upgrade request.` for every such GET (2 per tick).

### 3.2 macOS memory (no sudo)
- `sysctl -n kern.memorystatus_vm_pressure_level` → 1 normal, 2 warning, 4 critical (verify values).
- `sysctl -n vm.swapusage` → parse total/used/free.
- `sysctl -n hw.memsize`, and `vm_stat` (page size in its header line) → free, active, inactive, wired,
  compressed (occupied by compressor), purgeable.
- Batch the `sysctl` calls into one process per tick (`sysctl -n a b c`).

### 3.3 Thermal (no sudo)
- `pmset -g therm` → CPU speed / scheduler limits and thermal warning level. Capture fixtures in normal and in
  "heavy" state (Frank's benchmarks reach heavy pressure after ~2.5 min of full load). Show a clear THROTTLED marker.
- Added 2026-12-08: `notifyutil -g com.apple.system.thermalpressurelevel` gives the level macOS reports to
  apps (0 nominal, 1 moderate, 2 heavy, 3 trapping, 4 sleeping) — the "heavy" Frank sees. Primary signal;
  `pmset -g therm` adds the CPU limits. On this Mac, idle, `pmset` prints only "No … recorded" notes, so the
  throttled format is still unverified (needs a fixture under load).

### 3.4 CPU/GPU/power/temps via `macmon` (optional, no sudo)
- `macmon` (github.com/vladkens/macmon, Homebrew) reads Apple Silicon counters without root.
  **Before installing:** show Frank the formula/source and version; he approves the install.
- Run one long-lived child, e.g. `macmon pipe -i 1000` (check `macmon pipe --help` for the real flags), read one
  JSON object per line, keep the latest. Fields to look for (verify): CPU/GPU usage and frequency, CPU/GPU/ANE
  power, temperatures, RAM/swap.
- If absent: hide the section, print a one-line hint.
- **Verified 2026-12-08 (macmon 0.12.2, installed via Homebrew):** `macmon pipe [-i MS] [-s N] [--soc-info]`;
  `-s 0` (default) runs forever. One JSON object per line. Used fields: `cpu_usage_pct` (= freq-scaled ratio,
  0–1), `cpu_active_ratio`, `gpu_scaled_ratio`, `gpu_active_ratio`, `gpu_freq_mhz`, `gpu_mem_in_use`,
  `cpu_power`/`gpu_power`/`ane_power`/`ram_power`/`all_power`/`sys_power` (W), `temp.cpu_temp_avg`,
  `temp.gpu_temp_avg`, `fans[].rpm`/`max_rpm`, `memory.pressure_percent`. Also available: per-core tiers
  (M5 Max: 12 "P" + 6 "S" cores, 40 GPU cores), battery, disk/net counters. Fixture:
  `test/fixtures/macmon-pipe.jsonl`. Sample keys: `:cpu-pct :gpu-pct` (scaled, as macmon shows),
  `:cpu-active-pct :gpu-active-pct`, `:*-w`, `:cpu-temp-c :gpu-temp-c`, `:fans-rpm`.

### 3.5 Agent activity (phase 3, optional)
- Swival sessions via Frank's `bb-a2a-cli` (A2A streaming events), or Swival's herdr state reporting. Design only
  after phases 1–2 are solid; ask Frank first.

## 4. Data model

Each tick produces one EDN map; keep a ring buffer (atom, default 600 samples = 10 min).

```clojure
{:ts 1796760000123                ; epoch ms
 :omlx {:up? true :version "0.8.6rc1" :models ["Qwen4-35B-A3B-oQ6e-mtp"]
        :active 1 :waiting 0 :gen-tps 118.4 :prefill-tps nil
        :cache-efficiency 0.97 :mem-used 49303441408 :mem-max 120000000000
        :kernels {...} :ane-prefill {...}}
 :mem  {:pressure :normal :swap-used 0 :wired ... :compressed ... :free ...}
 :therm {:level :nominal :cpu-speed-limit 100 :throttled? false}
 :hw   {:cpu-pct 34.0 :gpu-pct 97.0 :cpu-w 9.1 :gpu-w 38.5 :temp-c 82.0}   ; from macmon, or nil
 :errors {:macmon "not installed"}}
```

Keys are kebab-case keywords; raw source responses never go into the sample (they may contain secrets/noise).

## 5. Commands (bb.edn tasks)

| Task | What it does |
|---|---|
| `bb once` | Collect one sample and pretty-print it as EDN (debugging; mirrors bb-nrepl-cli's EDN output style). |
| `bb tty` | Full-screen terminal panel, 1 s refresh, `q`/Ctrl-C to quit (restore the terminal). |
| `bb record FILE [--interval MS]` | Append one EDN (or JSONL with `--json`) sample per tick; prints nothing else. |
| `bb web [--port 8130]` | Phase 2: http-kit server on 127.0.0.1, `/` page + `/events` SSE stream of samples. |
| `bb test` | Run parser tests against fixtures. |

Config: `~/.config/bb-llm-monitor/config.edn` with defaults when absent:
```clojure
{:omlx-url "http://127.0.0.1:8123"
 :keychain-service "omlx-api-key"     ; read with: security find-generic-password -s <svc> -w
 :interval-ms 1000
 :history 600
 :macmon? true
 :web-port 8130}
```
Setup step for Frank (interactive; he types the key): `security add-generic-password -s omlx-api-key -a "$USER" -w`
(prompts for the value). Never pass the key on the command line yourself.

## 6. Terminal panel (phase 1)

Layout (about 100×24), plain ANSI, redraw in place:

```
oMLX 0.8.6rc1  Qwen4-35B-A3B-oQ6e-mtp   active 1  waiting 0   cache 97%
gen   118 tok/s  ▂▃▅▇▇▆▇█▇▆▅▆▇   prefill 4.7k tok/s (last)
model mem 46.1 / 120.0 GB  ███████████████░░░░░░░░░░░░░░  38%
macOS pressure NORMAL   swap 0 B   wired 52 GB  compressed 3 GB
thermal NOMINAL (CPU limit 100%)            ← red "THROTTLED" when limited
CPU 34%  GPU 97%  CPU 9 W  GPU 39 W  temp 82 °C   ▁▂▅▇█▇▇
```
- Sparklines with `▁▂▃▄▅▆▇█` over the ring buffer; colors: green/yellow/red thresholds (pressure, thermal, swap > 0,
  model mem > 90% of ceiling).
- No extra deps: write ANSI escapes directly; hide the cursor and restore it (and the screen) on exit/interrupt.
- **As built (2026-12-08):** alternate screen + hidden cursor + `stty -icanon -echo min 0`; each frame wrapped
  in synchronized output (`CSI ? 2026 h/l`), lines cleared to end and cut to the pane width (a cut line loses
  its colors). `q` quits; Ctrl-C / SIGTERM run a shutdown hook — both verified to restore `icanon echo` and
  the main screen, stop `macmon` and remove the lock. Terminal size re-read every 5 ticks. Rows: oMLX header,
  gen/prefill (live from the admin API, else session averages and a "live n/a" note), last completed request
  (from `/api/status` deltas), model memory bar, macOS memory, thermal, CPU/GPU/power, temps/fans + GPU
  sparkline, clock + recording file. `lines` is pure and tested (`test/llm_monitor/render/tty_test.clj`).
- **Change-only redraw (2026-12-12),** after Frank saw a flicker every ~2 s: `tty/render` diffs against the last
  frame and writes only changed lines (a full redraw only on the first frame, a resize or a line-count change;
  nothing at all when nothing changed). Each chart is re-sent only when its pixel checksum changes, and a changed
  chart is placed under a fresh image id before the old id is deleted, so it never blinks out between frames.
  Fixed 2026-12-18: the panel is cut to the pane's rows; in a short pane the lines past the bottom scrolled
  the screen and later redraws landed one row off.
- **Theme colours (2026-12-18):** `render/theme.clj` asks for text, background and ANSI green/yellow (OSC 10,
  11, 4;2, 4;3) in the same probe as kitty graphics. Charts draw in the theme's green and yellow (the colours
  the text labels already use, since text uses ANSI colours), a baseline between text and background, and a
  lighter fill on light themes; dark defaults when the terminal doesn't answer. Frank's Rex theme: green
  `#116329`, yellow `#9d5c00` on white.
- **Swap activity and events (2026-12-09):**
  - Swap row: used / total, swap-in and swap-out rates (bytes/s, from `vm_stat` `Swapins`/`Swapouts` deltas),
    a sparkline of in + out, and page-ins/s. Yellow above 1 MB/s, red above 10 MB/s. Rates also in each sample
    (`:swapin-bps :swapout-bps :pagein-bps :pageout-bps`).
  - Events (`src/llm_monitor/events.clj`, pure, tested): oMLX down/up; model loading, loaded (with load time),
    unloaded; request done (tokens out/in/cached, peak gen tok/s since the last one); thermal level change;
    throttling began/ended; memory pressure change; swapping began (> 10 MB/s) / stopped (< 1 MB/s, hysteresis);
    swap grew ≥ 256 MB in one tick. Warnings in yellow. The loop keeps the last 50; the panel shows the newest
    3, `e` shows as many as fit. A sample that raised events carries them under `:events`, so recordings have
    them. First live run caught "loaded Qwen4… in 14 s", "memory pressure warning → normal", "request done:
    300 out, 30 in, peak 140 tok/s".
- **Measured overhead (60 s, idle machine, oMLX idle):** bb ≈ 0.9% of one core, `macmon pipe -i 1000` ≈ 1.4%,
  per-tick commands (sysctl, vm_stat, notifyutil every tick; pmset every 5 s) ≈ 0.3% → **≈ 2.6% of one core**
  (≈ 0.15% of the 18-core machine). Over the < 1% target, mostly `macmon` — see §11.

## 7. Web dashboard (phase 2)

- `org.httpkit.server` (built into bb), bind 127.0.0.1, `/events` = text/event-stream of samples as JSON.
- Page built from Frank's template `~/Development/scittle-replicant-webawesome-kitchensink` (Scittle + Replicant +
  Web Awesome, no build step): cards per section, SVG sparklines/line charts drawn in Replicant.
- Ask Frank before adding any CDN dependency the template doesn't already use.

## 8. Project layout

```
bb-llm-monitor/
  bb.edn
  README.md                 ; usage, setup (Keychain, macmon), screenshots later
  llm-monitor-design.md     ; this file (design + architecture decisions)
  src/llm_monitor/
    config.clj  keychain.clj  sample.clj  ring.clj
    sources/omlx.clj  sources/mem.clj  sources/therm.clj  sources/macmon.clj
    render/tty.clj  render/web.clj (phase 2)
    record.clj  lock.clj  util.clj  main.clj
  rex/llm-monitor.lua       ; Rex action llm_monitor (loaded from ~/.config/rex/init.lua)
  resources/public/         ; phase 2 page
  test/llm_monitor/...      ; parser tests
  test/fixtures/            ; captured real outputs (redact nothing sensitive is in them; check)
```

## 9. Milestones and acceptance

1. **Sources + `bb once`:** each source parsed from fixtures and live; `bb once` prints a correct sample with oMLX
   up and with oMLX stopped. Tests pass.
2. **`bb tty`:** stable 1 s refresh for 10 min, < 1% CPU (check with `top`), clean exit restores the terminal.
   Validate during a real benchmark: tok/s tracks what oMLX reports; THROTTLED appears under sustained load.
3. **`bb record`:** run during one of Frank's benchmark rounds; samples line up with the run timeline.
4. **`bb web`** (phase 2) after Frank reviews 1–3.

Status 2026-12-08 (night):
- [x] 1 — sources + `bb once`, oMLX up (dev build) and down; tests pass. Gap: no oMLX fixture *under load*.
- [ ] 2 — `bb tty` built and verified for exit/restore, narrow panes, Rex action. 10-min soak passed
  (560 samples, RSS flat at 104–107 MB, bb ≈ 0.9% of a core; it exposed tick drift — 1085 ms average — fixed
  with a fixed cadence: now 999 ms average, 976–1019). Not yet: the < 1% CPU target (≈ 2.6% total, see §11),
  real-benchmark validation (needs a model loaded and the admin API).
- [ ] 3 — `bb record FILE` and `bb tty --record [FILE]` built (EDN, or JSONL for `.json(l)`/`--json`; default
  file `~/.local/state/bb-llm-monitor/<timestamp>.jsonl`); verified the key never appears in a recording.
  Not yet: a run during a benchmark.

## 10. Git

~~`git init`, commit per milestone with clear messages. No remote yet — Frank will create a GitHub repo
(probably private) and add it; then push. Don't create the remote repo yourself.~~

Commit per milestone with clear messages. Remote: public repo https://github.com/franks42/bb-llm-monitor
(`main`), created 2026-12-08 at Frank's request. Public, so never commit secrets or unredacted captures.

## 11. Open questions to resolve while building (report answers to Frank)

- ~~Do oMLX's token totals update during a request or only at the end?~~ Only at the end — see §3.1 findings.
- ~~How does `/admin/api/activity` authenticate, and is it worth it?~~ Main API key as Bearer; yes, it is the
  live source — see §3.1 findings.
- ~~Exact `macmon pipe` flags and JSON fields on the installed version.~~ Installed 0.12.2; see §3.4.
- `pmset -g therm` output in normal vs heavy states on macOS 27. (Normal captured; heavy needs a benchmark run.)
- ~~Recording default~~ — decided: only with `--record`.
- ~~Rex integration OK?~~ — approved; action added. ~~**Which key** for `llm_monitor`?~~ `shift+cmd+m`.
- ~~Is the Keychain key oMLX's **main** API key?~~ Yes — verified 2026-12-08 against `~/.omlx/settings.json`
  `auth.api_key` (compared in-process, never displayed). oMLX has no sub keys.
- Kitty graphics: which charts are worth real graphics vs. Unicode sparklines (§12.6)? Built a first pair
  (tok/s-or-GPU %, temperatures) to react to; and is ≈ 0.6% of a core for redrawing them every second OK, or
  redraw every 2–5 s?
- ~~Which oMLX should the monitor watch by default: the dev build on 8124 (running now) or the Homebrew one on
  8123?~~ Decided: the dev build on 8124 (see Decisions).
- ~~For live tok/s on the dev build: give it a main API key, or turn on `skip_api_key_verification`
  (loopback only)? Either is a change to oMLX settings, so it's Frank's to make.~~ Frank: turn on skip
  (2026-12-09). Set in `~/.omlx-dev/settings.json`; takes effect when the dev server restarts.
  (Meanwhile the monitor backs off 5 min after a 401/403, because each refusal is a WARNING in oMLX's log.)
- CPU target: ≈ 2.6% of one core measured, 1.4% of it `macmon`. Options: run `macmon` at 2 s (`-i 2000`)
  while the rest stays at 1 s; relax the target to "< 3% of one core"; or accept as is. Which?
- ~~May I load a model and send test requests to the dev oMLX to capture busy fixtures and check live tok/s?
  (Loads Qwen4 into memory; swap was already ~15.5 GB of 17 GB.)~~ Frank: yes (2026-12-09).

## 12. Launching

### 12.1 One monitor per machine
- oMLX's `/api/status` reports server-wide totals; it can't attribute requests or tokens to a client. Memory,
  thermal and `macmon` numbers are machine-wide too. So there is **one monitor per Mac running oMLX**, shared
  by all clients (Swival, pi, Claude Code, …). Placing it next to a client pane is only a display choice.
- Singleton: the monitor takes a lock file (e.g. `~/.local/state/bb-llm-monitor/monitor.lock` with its pid)
  so two copies never poll at once; a second start reports the running one and exits.

### 12.2 Finding oMLX
- URL from `:omlx-url` in `~/.config/bb-llm-monitor/config.edn` (default `http://127.0.0.1:8123`);
  `--url` overrides it for one run. No discovery.
- The monitor runs on the same Mac as oMLX (memory/thermal/`macmon` are local). If oMLX ever runs on another
  machine, run the monitor there and show it here with `rex -S HOST split … -- bb tty`.

### 12.3 Live data and recording
- `bb tty` keeps the last `:history` samples (default 10 min) in memory only.
- `bb tty --record [FILE]` also appends samples; without FILE it writes
  `~/.local/state/bb-llm-monitor/<start-timestamp>.jsonl`, one file per run. `bb record FILE` stays the
  headless variant.

### 12.4 Rex pane
- The monitor knows nothing about Rex: `bb tty` draws to its own terminal and works in any terminal.
- Rex starts it in a split beside the current pane:
  ```sh
  rex split -b "$REX_BLOCK" --split=below --ratio 25 --label llm-monitor -- bb tty
  ```
- Find-or-split: if a pane labelled `llm-monitor` already exists, move it next to the current pane
  (`rex move`) or focus it, instead of starting a second copy.

### 12.5 Rex command
- A custom action via `rex.action` in `~/.config/rex/init.lua`: `rex do llm_monitor` does the find-or-split
  beside the focused pane; `rex.bind` gives it a key. Check the Lua API in the Rex docs before writing it.
- A small shell wrapper (`llm-mon`) runs the same logic outside an action (scripts, other terminals).
  Built as `bin/llm-mon`: in Rex with no arguments → `rex do llm_monitor` (find-or-split); otherwise →
  `bb tty` in the current terminal, passing arguments through. Not on PATH yet (Frank's call: symlink into
  `~/.local/bin`?).
- Not auto-started when a client starts: with one shared monitor, an explicit key / `rex do` is simpler
  and predictable.
- Implemented 2026-12-08 in `rex/llm-monitor.lua` (in this repo), loaded from `~/.config/rex/init.lua` by a
  marked `bb-llm-monitor` block: `dofile(".../rex/llm-monitor.lua").setup({ key = nil })`. Finds a pane
  labelled `llm-monitor` in the session and focuses it, else `rex.session.new_split` below the focused pane
  (ratio 0.25, focus stays on the client). Args: `ratio`, and `command` (placeholder, for testing placement).
  Runs `bb --config <repo>/bb.edn tty`. Key: `setup({ key = "shift+cmd+m" })` in `init.lua`.
- 2026-12-18: if the `llm-monitor` pane's foreground program isn't `bb` (the monitor exited, or Rex restored
  the pane as a plain shell after a restart), the action types the command there again (`rex send` +
  `send-key enter`, detached). Actions don't have Rex's folder on PATH, so `rex` is called by its full path
  (`setup{ rex = ... }` overrides it).

### 12.6 Terminal and graphics
- Not Rex-specific, but not "any terminal" either: target a **modern libghostty-based terminal** (Rex,
  Ghostty) — truecolor, Unicode block/braille glyphs, synchronized output (`CSI ? 2026 h/l`) for flicker-free
  redraws.
- **Kitty graphics protocol optional, used when available:** detect at startup by sending a graphics query
  (`ESC _G i=31,s=1,v=1,a=q,t=d,f=24;AAAA ESC \`) followed by a DA1 request (`ESC [ c`); a graphics reply
  before the DA1 reply means supported. With it: real line charts (tok/s, temps, memory) rendered as PNG/RGBA
  images in place of sparklines. Without it: Unicode sparklines (§6). A `--no-graphics` flag forces the fallback.
- Graphics are phase-1.5: `bb tty` ships with Unicode first, then adds the kitty path behind detection.
- **As built (2026-12-08):** `render/kitty.clj` draws line charts (line + faint fill) into a transparent
  RGBA canvas, zlib-compresses it (`o=z`) and sends it in 4 KB base64 chunks with a fixed image id and
  placement (`a=T,i=N,p=1,C=1,q=2`), so each frame replaces the previous chart (~3 KB per chart). Probe at
  startup: graphics query + `CSI 16 t` (cell size) + DA1, 500 ms max. Rex answers `_Gi=31;OK`, cells 8×16 px;
  a test chart sent with `q=0` got `OK`. Under the text: one label row, then two charts 4 rows tall, 2 px per
  sample: left = live gen tok/s when the admin API answers, else GPU %; right = CPU (orange) / GPU (green)
  temperature 30–110 °C. Shown only with ≥ 40 columns and enough rows; `--no-graphics` turns it off; images
  deleted on exit. Cost: bb ≈ 1.5% of a core with charts vs ≈ 0.9% without (charts redrawn every tick).
  `kitty/png-bytes` exports a canvas as PNG for checking a chart outside a terminal.
  **Not yet seen by eye** — `rex capture` shows text only; Frank to look (`shift+cmd+m`, pane ≥ 15 rows).

## 13. Ideas backlog

Not decided; candidates to pick from after Frank's review of milestones 1–3.

### 13.1 From terminal-activity (github.com/govijr/terminal-activity, looked at 2026-12-09)

Local clone: `~/Development/terminal-activity`. Key files: `src/sample.cpp` (kernel reads), `src/model.cpp`
(rates, history, events), `src/palette.hpp` (theme colours), `src/main.cpp` (`--dump`, `--shot`).

A C++ kitty-graphics activity monitor for macOS (CPU cores, memory, network, processes, an animated "wall").
No licence file, so ideas only, no code. What fits an LLM monitor:

- **`--shot FILE.png`**: draw one frame to a picture without a terminal. For us: render the panel's charts
  (we already have `kitty/png-bytes`) so a frame can be checked, attached to a bug report, or seen by Claude,
  which can read PNGs but not kitty images.
- **Swap/page-in rate, not just swap size.** _Built 2026-12-09, see §6._ It shows page-ins per second with a history chart. Swap _activity_
  is the real sign the model is being paged out (here: swap ~15.5 of 17 GB used, but is it moving?). `vm_stat`
  already gives `Pageins`/`Pageouts`/`Swapins`/`Swapouts` totals; diff them per tick.
- **Activity events**: _Built 2026-12-09, see §6 (request started and TTFT not yet)._ A short log of notable moments ("CPU above 80%", "Swap grew by N MB"), kept for the run.
  Ours could be: model loaded/unloaded (with load time), request started/finished (tokens, tok/s, TTFT),
  thermal level changed, throttling began/ended, memory pressure changed, swap grew, oMLX down/up. Written to
  the recording too, so a benchmark log explains its own dips.
- **Memory "used" as Activity Monitor counts it** (app + wired + compressed), so our number matches what Frank
  sees there.
- **Per-process view of oMLX itself**: CPU % and memory footprint of the server process (pid from the port),
  next to the model memory oMLX reports.
- **Keys**: space pauses (freeze the display to read it), digits pick a card to enlarge, `e` shows events.
- **Theme colours**: it asks the terminal for its colours (OSC 10/11 queries) and keeps contrast readable;
  falls back to ANSI 0/7 when the terminal doesn't answer (~~Rex 1.0.2 doesn't~~ — wrong: re-tested 2026-12-18, Rex answers; see §13.3 item 4). Our charts use fixed colours.
- **`--dump`** equals our `bb once`; its `--no-network` matches our "skip the costly sources" idea (`macmon`
  off, pmset less often) for a lower-CPU mode.

### 13.2 A read-only MCP server for the monitor (2026-12-09)

Prompted by json-render's MCP Apps integration (json-render.dev/docs/api/mcp). json-render itself doesn't fit:
React/Node/npm, nothing for terminals, and our web dashboard (phase 2) already takes the same data-driven
approach with Scittle/Replicant over SSE.

The idea: a small **read-only MCP server** so agents (Claude Code, pi, Swival) can ask the monitor about the
machine instead of guessing:

- Tools, for example: `status` (oMLX up, model loaded, active/waiting, live gen/prefill tok/s, model memory),
  `health` (memory pressure, swap used and swap traffic, thermal level, throttling), `events` (the recent
  events log, so an agent can explain a slowdown it saw).
- Use: an agent checks before starting a long run (busy? swapping? throttled?), or explains afterwards why a
  benchmark dipped.
- Optional later: as an **MCP App**, the same tool could return a small live status card that Claude desktop
  and other MCP Apps clients show in the chat.
- Fits the rules: read-only, local only (stdio), the API key never in a result. It reads what the running
  monitor already collects (shared state or the lock holder) instead of polling oMLX a second time.
- Overlaps §3.5 (agent activity, phase 3): ask Frank before building, as that section says.

**Order (decided 2026-12-11): state file + CLI first, MCP later and optional.**

1. **State file:** the running monitor writes its latest sample and recent events each tick to
   `~/.local/state/bb-llm-monitor/state.json` (atomic rename, no API key, removed or marked stale on exit).
   Rates and events need history, so a one-off query can't produce them; the running monitor can.
2. **CLI:** `llm-mon status --json` and `llm-mon events` read that file: instant, no second oMLX poll, testable,
   and usable by any agent with a shell (Claude Code, pi, Swival) plus Frank by hand. Agents learn about it from
   a line in CLAUDE.md/AGENTS.md or a skill. If no monitor runs, fall back to `bb once` (no rates or events).
3. **MCP (only if needed):** a thin stdio wrapper over the same file, for clients without a shell or for the
   MCP App status card. Costs: hand-written JSON-RPC in bb (no SDK), per-client registration, tool
   definitions in every session's context.

**Built 2026-12-12 (steps 1 and 2):** `src/llm_monitor/state.clj`; `bb status [--json]`, `bb events [-n N] [--json]`,
also as `llm-mon status` / `llm-mon events`.

- The file holds `{pid, interval-ms, written-at, sample, events}` (mode 600). It counts as stale when its writer
  has exited or it is older than 5 ticks (at least 5 s); `tty`/`record` delete it on exit.
- `status` prints a short summary (oMLX, speed, memory/swap, thermal, source); `--json` adds `source`
  (`monitor` or `once`), `monitor-pid` and `age-ms`. With a monitor running it answers in ~0.05 s; without one
  it takes a one-off sample in ~1.3 s and says so.
- `events` only reads the file: with no monitor it says events are only kept by a running monitor.
- ~~Not done yet: the line in CLAUDE.md/AGENTS.md that tells agents about it (step 2's last part)~~ — added to `~/.claude/CLAUDE.md` 2026-12-12 ("Local LLM machine health"). Still not done: MCP (step 3).

### 13.3 From rex-stack (github.com/tornikegomareli/rex-stack, looked at 2026-12-18)

Tornike Gomareli's Rex plugins for working with coding agents (MIT, Go/Lua/TypeScript). Its agent monitor
(`internal/monitor/`) shows what each _coding agent_ uses of the machine (CPU, memory, power, network, disk summed
over the agent's process tree, plus listening ports); it knows nothing about oMLX, tok/s, swap or thermal. It
complements llm-mon rather than overlapping. MIT, so code may be reused with attribution; in practice we port ideas.

1. **Agent state from Rex** — agents such as Claude Code report a state to Rex (working, blocked/waiting, idle/done,
   error); one `rex do -e` Lua script reads it for every pane (`block.method` `program_status`, also `process`
   and `ports`; see `internal/monitor/panes.go`). For us: events like "Claude in X finished" / "pi waits for
   you", and which agent is driving oMLX while a request is active. This is §3.5 (phase 3): ask Frank first.
2. **Power per process** — `proc_pid_rusage` (`ri_energy_nj`) gives energy per process, turned into watts
   (`internal/monitor/proc_darwin.go`). For us: watts of the oMLX process itself. bb can't call libproc, so it
   needs a small helper or a CLI that exposes it; not a quick win.
3. **Smoothed numbers** — it samples 10×/s and shows 1-second averages, so numbers flow. For us: a short rolling
   average for tok/s.
4. **Theme colours** — asks the terminal for background/text (OSC 11/10, 300 ms timeout, defaults otherwise) and
   derives every other colour from them (`internal/monitor/color.go`). We noted Rex 1.0.2 didn't answer; rex-stack
   relies on it, so re-test with current Rex.
   **Re-tested 2026-12-18 (Rex 1.0.1, `TERM_PROGRAM=rex`): it answers** OSC 10, 11 and 4 in a fresh pane, in
   `rgb:RRRR/GGGG/BBBB` form ending with ST. Frank's theme is light: background `#ffffff`, text `#1f2328`, colour 1
   (red) `#cf222e`. So the panel's fixed colours and faint chart fills, chosen for a dark background, should be
   checked on white; deriving them from the replied colours is now possible. **Built 2026-12-18** (§6).
5. **A real Rex plugin** — each part ships as a plugin (`rex-plugin.toml`, `rex/config.lua`) with a configurable
   key (`leader` option) and a launcher entry, instead of our `dofile` line in `~/.config/rex/init.lua`.
6. **Urgent state in the title, glyph marks in events** — the title shows the most urgent state first (memory
   pressure, waiting agents, high CPU); events carry ● ▲ ◆ ○ marks by kind.

Already done the same way: redraw only what changed, in one synchronized update (§6, 2026-12-12).

## Decisions

- 2026-12-08: Renamed `HANDOFF.md` → `llm-monitor-design.md`; it is the living design + decisions doc.
- 2026-12-08: One monitor per oMLX machine, shared by all clients — `/api/status` is server-wide, no per-client attribution.
- 2026-12-08: The monitor is terminal-agnostic; Rex only hosts it in a pane — keeps it usable anywhere and Rex glue thin.
- 2026-12-08: No auto-start with clients; launch explicitly via Rex action/key or wrapper — one shared instance.
- 2026-12-08: Recording only with `--record` — no files written unless asked.
- 2026-12-08: Rex action `llm_monitor` added; its Lua lives in this repo, `init.lua` only loads it — versioned with the project.
- 2026-12-08: Live tok/s from `/admin/api/activity` (main key) rather than `/api/status` deltas — totals only move when a request ends.
- 2026-12-08: Thermal level from `notifyutil` thermalpressurelevel, `pmset` for limits — no sudo, matches macOS "heavy".
- 2026-12-08: Terminal target is libghostty-based (Rex, Ghostty); kitty graphics optional, auto-detected, Unicode fallback — real charts where possible, still works without.
- 2026-12-08: GitHub repo is public (franks42/bb-llm-monitor) — Frank's call; fixtures and docs must stay secret-free.
- 2026-12-08: Watch the patched oMLX dev build on 127.0.0.1:8124 (set in `~/.config/bb-llm-monitor/config.edn`) — it runs Qwen4 until the upstream PR lands; switch back to 8123 then. Code default stays 8123.
- 2026-12-08: Rex key `shift+cmd+m` → `llm_monitor` — Frank's pick.
- 2026-12-08: macmon 0.12.2 installed (Homebrew) and used as one long-running `macmon pipe` child — Frank approved; CPU/GPU/power/temps without sudo.
- 2026-12-08: Back off 5 min after the admin API refuses the key — each refusal is a WARNING in oMLX's log.
- 2026-12-08: `pmset -g therm` polled every 5 s, notifyutil every tick — pmset is the costliest command, limits change slowly.
- 2026-12-08: Lock file `~/.local/state/bb-llm-monitor/monitor.lock` for `tty` and `record` — one poller per machine.
- 2026-12-08: Recording format follows the file: `.json`/`.jsonl` or `--json` → JSONL, else EDN — `bb record FILE` stays EDN by default as the spec says, `--record` defaults to JSONL.
- 2026-12-08: Fixed tick cadence (deadline += interval; skip ahead when late) — the sleep-after-work loop drifted ~8%.
- 2026-12-08: Kitty charts drawn in-process (RGBA canvas, zlib, base64 chunks), no image library — Babashka has no ImageIO; Rex supports the protocol.
- 2026-12-09: Dev oMLX gets `skip_api_key_verification` on (loopback bind) — Frank's choice, for live tok/s from the admin API without a key.
- 2026-12-09: `~/.local/bin/llm-mon` symlinks `bin/llm-mon` — on PATH for any terminal.
- 2026-12-09: oMLX GETs use an HTTP/1.1 client — the default h2c upgrade attempt made uvicorn log a warning on every poll.
- 2026-12-09: Events are derived from consecutive samples (pure `events/detect`), not a separate poller — no extra cost, testable, and recordings carry them.
- 2026-12-11: Agent access starts as a state file + `llm-mon status`/`events` CLI; MCP is an optional thin wrapper later — cheaper, testable, works for every shell-based agent (§13.2).
- 2026-12-12: `llm-mon` resolves its own symlink — via `~/.local/bin` it looked for `bb.edn` in `~/.local`, so the symlink only worked inside Rex.
