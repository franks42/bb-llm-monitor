(ns llm-monitor.sources.mem
  "macOS memory without sudo: one `sysctl -n` and one `vm_stat` per tick."
  (:require [clojure.string :as str]
            [llm-monitor.util :as u]))

(def sysctl-keys ["kern.memorystatus_vm_pressure_level" "vm.swapusage" "hw.memsize"])

;; kern.memorystatus_vm_pressure_level: 1 normal, 2 warning, 4 critical.
(def pressure-levels {1 :normal 2 :warning 4 :critical})

(defn- mb->bytes [s] (some-> (u/parse-double* s) (* 1024 1024) long))

(defn parse-swapusage
  "\"total = 17408.00M  used = 15956.56M  free = 1451.44M  (encrypted)\""
  [s]
  (let [grab (fn [k] (some->> s (re-find (re-pattern (str k " = ([\\d.]+)M"))) second mb->bytes))]
    {:swap-total (grab "total") :swap-used (grab "used") :swap-free (grab "free")}))

(defn parse-sysctl
  "Output of `sysctl -n` with sysctl-keys, one value per line in that order."
  [out]
  (let [[pressure swap memsize] (str/split-lines out)
        level (u/parse-long* pressure)]
    (merge {:pressure (get pressure-levels level (if level (keyword (str "level-" level)) :unknown))
            :pressure-level level
            :total (u/parse-long* memsize)}
           (parse-swapusage swap))))

(def vm-stat-fields
  {"Pages free" :free
   "Pages active" :active
   "Pages inactive" :inactive
   "Pages speculative" :speculative
   "Pages wired down" :wired
   "Pages purgeable" :purgeable
   "File-backed pages" :file-backed
   "Anonymous pages" :anonymous
   "Pages stored in compressor" :compressed-logical
   "Pages occupied by compressor" :compressed
   ;; running totals since boot (pages, kept as bytes like the rest)
   "Pageins" :pageins
   "Pageouts" :pageouts
   "Swapins" :swapins
   "Swapouts" :swapouts})

(defn parse-vm-stat
  "Byte counts for the vm_stat fields we use; page size from the header."
  [out]
  (let [[header & lines] (str/split-lines out)
        page (or (some-> (re-find #"page size of (\d+) bytes" header) second parse-long) 16384)]
    (into {}
          (keep (fn [line]
                  (when-let [[_ k v] (re-find #"^\"?([^:\"]+)\"?:\s+(\d+)\." line)]
                    (when-let [kw (vm-stat-fields k)]
                      [kw (* page (parse-long v))]))))
          lines)))

(defn rates
  "Bytes per second moved by paging and swapping between two mem maps taken
  dt-ms apart; nil entries when not comparable (first tick, counter reset)."
  [prev cur dt-ms]
  (let [rate (fn [k]
               (let [a (get prev k) b (get cur k)]
                 (when (and (number? a) (number? b) (>= b a) (pos? (or dt-ms 0)))
                   (/ (- b a) (/ dt-ms 1000.0)))))]
    {:swapin-bps (rate :swapins)
     :swapout-bps (rate :swapouts)
     :pagein-bps (rate :pageins)
     :pageout-bps (rate :pageouts)}))

(defn collect []
  (let [[s s-err] (u/try-source (parse-sysctl (apply u/sh-out "sysctl" "-n" sysctl-keys)))
        [v v-err] (u/try-source (parse-vm-stat (u/sh-out "vm_stat")))]
    {:value (when (or s v) (merge s v))
     :error (some->> [s-err v-err] (remove nil?) seq (str/join "; "))}))
