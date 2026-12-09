(ns llm-monitor.sources.therm
  "Thermal state without sudo.
  - `notifyutil -g com.apple.system.thermalpressurelevel`: the level macOS
    reports to apps (0 nominal, 1 moderate, 2 heavy, 3 trapping, 4 sleeping,
    from OSThermalNotification.h).
  - `pmset -g therm`: CPU speed / scheduler limits once throttling has been
    recorded; prints only \"Note: No ... recorded\" lines otherwise."
  (:require [clojure.string :as str]
            [llm-monitor.util :as u]))

(def levels {0 :nominal 1 :moderate 2 :heavy 3 :trapping 4 :sleeping})

(defn parse-pressure-level
  "\"com.apple.system.thermalpressurelevel 0\""
  [out]
  (let [n (some-> (re-find #"(\d+)\s*$" (str/trim out)) second parse-long)]
    {:level (get levels n (if n (keyword (str "level-" n)) :unknown))
     :level-n n}))

(defn parse-pmset
  "Limits from `pmset -g therm`; absent keys mean nothing has been recorded.
  The throttled format is from memory, not yet seen on this Mac (no heavy
  fixture yet) — parsed defensively."
  [out]
  (let [num (fn [re] (some-> (re-find re out) second parse-long))]
    {:cpu-speed-limit (num #"CPU_Speed_Limit\s*=\s*(\d+)")
     :cpu-scheduler-limit (num #"CPU_Scheduler_Limit\s*=\s*(\d+)")
     :cpu-available-cpus (num #"CPU_Available_CPUs\s*=\s*(\d+)")
     :thermal-warning (num #"[Tt]hermal warning level set to (\d+)")
     :performance-warning (num #"[Pp]erformance warning level set to (\d+)")}))

(defn throttled?
  [{:keys [level-n cpu-speed-limit cpu-scheduler-limit thermal-warning]}]
  (boolean (or (and level-n (>= level-n 2))
               (and cpu-speed-limit (< cpu-speed-limit 100))
               (and cpu-scheduler-limit (< cpu-scheduler-limit 100))
               (and thermal-warning (pos? thermal-warning)))))

(def pmset-every-ms
  "pmset is the costliest per-tick command (~3 ms CPU) and its limits change
  slowly; the pressure level (notifyutil) is still read every tick."
  5000)

(defonce ^:private pmset-cache (atom {:at 0 :result nil}))

(defn- pmset-cached []
  (let [{:keys [at result]} @pmset-cache
        now (System/currentTimeMillis)]
    (if (and result (< (- now at) pmset-every-ms))
      result
      (:result (reset! pmset-cache {:at now
                                    :result (u/try-source (parse-pmset (u/sh-out "pmset" "-g" "therm")))})))))

(defn collect []
  (let [[l l-err] (u/try-source (parse-pressure-level
                                 (u/sh-out "notifyutil" "-g" "com.apple.system.thermalpressurelevel")))
        [p p-err] (pmset-cached)
        m (into {} (remove (comp nil? val)) (merge l p))]
    {:value (when (or l p) (assoc m :throttled? (throttled? m)))
     :error (some->> [l-err p-err] (remove nil?) seq (str/join "; "))}))
