(ns llm-monitor.state
  "Shared state for agents and the `status`/`events` CLI: the running monitor
  writes its latest sample and recent events to state.json each tick (atomic
  rename), and removes it on exit. Holds no secrets: samples never contain the
  API key or raw responses."
  (:require [babashka.fs :as fs]
            [cheshire.core :as json]
            [llm-monitor.record :as record]))

(def state-file (str record/state-dir "/state.json"))

(defn- pid [] (.pid (java.lang.ProcessHandle/current)))

(defn- alive? [p]
  (let [h (java.lang.ProcessHandle/of p)]
    (and (.isPresent h) (.isAlive ^java.lang.ProcessHandle (.get h)))))

(defn snapshot
  "What goes into the file."
  [sample events interval-ms]
  {:pid (pid)
   :interval-ms interval-ms
   :written-at (System/currentTimeMillis)
   :sample sample
   :events (vec events)})

(defn write!
  "Write the snapshot to `file` via a temp file and an atomic move, so a
  reader never sees half a file."
  ([snap] (write! state-file snap))
  ([file snap]
   (let [dir (fs/parent (fs/absolutize file))
         _ (fs/create-dirs dir)
         tmp (fs/create-temp-file {:dir dir :prefix ".state-" :suffix ".tmp"})]
     (spit (str tmp) (json/generate-string snap))
     (fs/move tmp file {:replace-existing true :atomic-move true}))))

(defn remove!
  "Delete the file if this process wrote it."
  ([] (remove! state-file))
  ([file]
   (try
     (when (and (fs/exists? file)
                (= (pid) (:pid (json/parse-string (slurp file) true))))
       (fs/delete-if-exists file))
     (catch Exception _ nil))))

(defn stale?
  "A snapshot is stale when its writer is gone, or it is older than five
  ticks (at least 5 s)."
  ([snap] (stale? snap (System/currentTimeMillis) alive?))
  ([{:keys [pid written-at interval-ms]} now alive-fn]
   (or (not (and pid (alive-fn pid)))
       (not (number? written-at))
       (> (- now written-at) (max 5000 (* 5 (or interval-ms 1000)))))))

(defn- keywordize-levels
  "JSON turns keyword values into strings; give back the ones code compares."
  [snap]
  (-> snap
      (update-in [:sample :mem :pressure] #(some-> % keyword))
      (update-in [:sample :therm :level] #(some-> % keyword))
      (update :events (fn [es] (mapv #(-> % (update :kind keyword) (update :level keyword)) es)))))

(defn read-state
  "The snapshot with :stale? set, or nil when there is no readable file."
  ([] (read-state state-file))
  ([file]
   (try
     (when (fs/exists? file)
       (let [snap (keywordize-levels (json/parse-string (slurp file) true))]
         (assoc snap :stale? (stale? snap))))
     (catch Exception _ nil))))

;; ---- what `status` reports -------------------------------------------------

(defn- round1 [x] (when (number? x) (/ (Math/round (* 10.0 (double x))) 10.0)))

(defn summary
  "The parts of a sample an agent asks about: is oMLX busy, how fast, is the
  machine swapping or throttled. Plain data, nils where a source is n/a."
  [{:keys [ts omlx mem therm hw errors]}]
  {:ts ts
   :omlx (if-not (:up? omlx)
           {:up? false}
           {:up? true
            :version (:version omlx)
            :models (:models omlx)
            :default-model (:default-model omlx)
            :active (:active omlx)
            :waiting (:waiting omlx)
            :live? (boolean (:admin? omlx))
            :gen-tps (round1 (:gen-tps omlx))
            :prefill-tps (round1 (:prefill-tps omlx))
            :avg-gen-tps (round1 (:avg-gen-tps omlx))
            :avg-prefill-tps (round1 (:avg-prefill-tps omlx))
            :model-mem-used (:mem-used omlx)
            :model-mem-max (:mem-max omlx)})
   :health {:mem-pressure (:pressure mem)
            :swap-used (:swap-used mem)
            :swap-total (:swap-total mem)
            :swap-in-bps (:swapin-bps mem)
            :swap-out-bps (:swapout-bps mem)
            :thermal (:level therm)
            :throttled? (:throttled? therm)
            :cpu-pct (round1 (:cpu-pct hw))
            :gpu-pct (round1 (:gpu-pct hw))
            :sys-w (round1 (:sys-w hw))
            :cpu-temp-c (round1 (:cpu-temp-c hw))
            :gpu-temp-c (round1 (:gpu-temp-c hw))}
   :errors errors})

(defn- gb [b] (if (number? b) (format "%.1f GB" (/ (double b) 1073741824.0)) "n/a"))
(defn- rate [b] (cond (not (number? b)) "n/a"
                      (< b 1024) "0"
                      (< b 1048576) (format "%.0f KB/s" (/ (double b) 1024))
                      :else (format "%.1f MB/s" (/ (double b) 1048576))))
(defn- n [x] (if (nil? x) "n/a" (str x)))

(defn text-lines
  "Human-readable `status`: a few lines, no colour (safe to pipe)."
  [{:keys [omlx health errors]} source]
  (let [{:keys [mem-pressure swap-used swap-total swap-in-bps swap-out-bps thermal throttled?
                cpu-pct gpu-pct sys-w cpu-temp-c gpu-temp-c]} health]
    (concat
     [(if-not (:up? omlx)
        "oMLX   down"
        (str "oMLX   " (:version omlx) "  "
             (or (first (:models omlx)) (str (n (:default-model omlx)) " (not loaded)"))
             "  active " (n (:active omlx)) "  waiting " (n (:waiting omlx))))
      (when (:up? omlx)
        (if (:live? omlx)
          (str "speed  gen " (n (:gen-tps omlx)) " tok/s  prefill " (n (:prefill-tps omlx)) " tok/s")
          (str "speed  live n/a  session avg gen " (n (:avg-gen-tps omlx))
               " / prefill " (n (:avg-prefill-tps omlx)) " tok/s")))
      (str "memory pressure " (n (some-> mem-pressure name)) "  swap " (gb swap-used) " / " (gb swap-total)
           "  in " (rate swap-in-bps) "  out " (rate swap-out-bps))
      (str "thermal " (n (some-> thermal name)) (when throttled? "  THROTTLED")
           "  cpu " (n cpu-pct) "%  gpu " (n gpu-pct) "%  " (n sys-w) " W  "
           (n cpu-temp-c) "/" (n gpu-temp-c) " °C")
      (str "source " source)]
     (for [[k v] errors] (str "error  " (name k) ": " v)))))

(defn source-label
  "Where the numbers came from, for humans and agents."
  [snap]
  (cond (nil? snap) "one-off sample (no monitor running: no rates or events)"
        (:stale? snap) "one-off sample (monitor state is stale: no rates or events)"
        :else (str "running monitor (pid " (:pid snap) ")")))

(defn event-line [{:keys [ts level msg]}]
  (str (-> (java.time.Instant/ofEpochMilli ts)
           (.atZone (java.time.ZoneId/systemDefault))
           .toLocalTime (.withNano 0) str)
       (when (= level :warn) "  [warn]") "  " msg))
