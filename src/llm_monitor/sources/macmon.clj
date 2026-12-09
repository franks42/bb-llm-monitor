(ns llm-monitor.sources.macmon
  "CPU/GPU/power/temps via `macmon` (optional). Phase 1: detect only; the
  long-running `macmon pipe` reader comes once macmon is installed and its
  flags and JSON fields are verified."
  (:require [babashka.fs :as fs]))

(defn installed? [] (some? (fs/which "macmon")))

(defn collect [_cfg]
  (if (installed?)
    {:value nil :error "macmon reader not implemented yet"}
    {:value nil :error "not installed (brew install macmon)"}))
