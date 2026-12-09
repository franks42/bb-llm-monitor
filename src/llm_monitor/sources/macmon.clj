(ns llm-monitor.sources.macmon
  "CPU/GPU/power/temps via `macmon pipe` (optional, no sudo; verified with
  macmon 0.12.2). One long-running child prints one JSON object per line
  every interval; a reader thread keeps the latest parsed sample."
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [cheshire.core :as json]
            [clojure.java.io :as io]))

(defn installed? [] (some? (fs/which "macmon")))

(defn- pct [x] (some-> x (* 100.0)))

(defn parse-line
  "Kebab-case map from one `macmon pipe` JSON line (keyword keys).
  *-pct values are macmon's frequency-scaled usage (what macmon's own UI
  shows); *-active-pct is the plain residency ratio."
  [m]
  {:cpu-pct (pct (:cpu_usage_pct m))
   :cpu-active-pct (pct (:cpu_active_ratio m))
   :gpu-pct (pct (:gpu_scaled_ratio m))
   :gpu-active-pct (pct (:gpu_active_ratio m))
   :gpu-freq-mhz (:gpu_freq_mhz m)
   :gpu-mem-in-use (:gpu_mem_in_use m)
   :cpu-w (:cpu_power m)
   :gpu-w (:gpu_power m)
   :ane-w (:ane_power m)
   :ram-w (:ram_power m)
   :chip-w (:all_power m)
   :sys-w (:sys_power m)
   :cpu-temp-c (get-in m [:temp :cpu_temp_avg])
   :gpu-temp-c (get-in m [:temp :gpu_temp_avg])
   :fans-rpm (mapv :rpm (:fans m))
   :fans-max-rpm (some->> (:fans m) (keep :max_rpm) seq (apply max))
   :mem-pressure-pct (get-in m [:memory :pressure_percent])})

;; --- the long-running child

(defonce ^:private state (atom {:proc nil :latest nil :at 0 :error nil}))

(defn start!
  "Start `macmon pipe -i interval-ms` once; no-op if running or not installed."
  [interval-ms]
  (when (and (installed?) (nil? (:proc @state)))
    (let [proc (p/process ["macmon" "pipe" "-i" (str interval-ms)] {:err :discard})]
      (swap! state assoc :proc proc :error nil)
      (future
        (try
          (with-open [r (io/reader (:out proc))]
            (doseq [line (line-seq r)]
              (try
                (swap! state assoc :latest (parse-line (json/parse-string line true))
                       :at (System/currentTimeMillis))
                (catch Exception _ nil))))
          (catch Exception e (swap! state assoc :error (ex-message e))))
        (swap! state assoc :proc nil :error (or (:error @state) "macmon exited")))
      proc)))

(defn stop! []
  (when-let [proc (:proc @state)]
    (p/destroy proc)
    (swap! state assoc :proc nil)))

(defn await-first!
  "Block until a sample has arrived or timeout-ms passed (for `bb once`)."
  [timeout-ms]
  (let [deadline (+ (System/currentTimeMillis) timeout-ms)]
    (while (and (nil? (:latest @state)) (< (System/currentTimeMillis) deadline))
      (Thread/sleep 50))))

(defn collect
  "Latest sample; stale (older than 3 intervals) counts as an error."
  [{:keys [interval-ms] :or {interval-ms 1000}}]
  (let [{:keys [latest at error proc]} @state
        age (- (System/currentTimeMillis) at)]
    (cond
      (not (installed?)) {:value nil :error "not installed (brew install macmon)"}
      (and latest (< age (* 3 interval-ms))) {:value latest :error nil}
      latest {:value nil :error (str "stale (" age " ms)")}
      :else {:value nil :error (or error (if proc "waiting for first sample" "not started"))})))
