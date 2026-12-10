(ns llm-monitor.main
  (:require [clojure.pprint :as pp]
            [llm-monitor.config :as config]
            [llm-monitor.events :as events]
            [llm-monitor.lock :as lock]
            [llm-monitor.record :as record]
            [llm-monitor.render.tty :as tty]
            [llm-monitor.ring :as ring]
            [llm-monitor.sample :as sample]
            [llm-monitor.sources.macmon :as macmon]))

(defn parse-args
  "Flags: --url URL, --interval MS, --record [FILE], --json, and one
  positional FILE (for `bb record`)."
  [args]
  (loop [[a & more] args, opts {}]
    (cond
      (nil? a) opts
      (= a "--url") (recur (rest more) (assoc opts :omlx-url (first more)))
      (= a "--interval") (recur (rest more) (assoc opts :interval-ms (parse-long (first more))))
      (= a "--json") (recur more (assoc opts :json? true))
      (= a "--no-graphics") (recur more (assoc opts :graphics? false))
      (= a "--record") (if (and (first more) (not (.startsWith ^String (first more) "--")))
                         (recur (rest more) (assoc opts :record (first more)))
                         (recur more (assoc opts :record :default)))
      (.startsWith ^String a "--") (throw (ex-info (str "unknown flag: " a) {}))
      (:file opts) (throw (ex-info (str "unexpected argument: " a) {}))
      :else (recur more (assoc opts :file a)))))

(defn- usage-error
  "Print an ex-info's message (bad flags etc.) without a stack trace."
  [f]
  (fn [args]
    (try (f args)
         (catch clojure.lang.ExceptionInfo e
           (binding [*out* *err*] (println "bb-llm-monitor:" (ex-message e)))
           (System/exit 2)))))

(defn- die [msg]
  (binding [*out* *err*] (println msg))
  (System/exit 1))

(defn- once* [args]
  (let [cfg (config/load-config (parse-args args))]
    (when (:macmon? cfg)
      (macmon/start! (:interval-ms cfg))
      (macmon/await-first! (+ (:interval-ms cfg) 1500)))
    (try
      (pp/pprint (sample/collect cfg nil))
      (finally
        (macmon/stop!)
        (shutdown-agents)))))

(defn- run-loop
  "Poll on a fixed cadence (tick n at start + n*interval, no drift) until
  stop? returns true; a tick that runs late skips ahead instead of bunching
  up. on-sample gets the history and the kept events; a sample that raised
  events carries them under :events (so recordings have them too)."
  [cfg on-sample stop?]
  (let [interval (:interval-ms cfg)]
    (loop [history [] evs [] deadline (+ (System/currentTimeMillis) interval)]
      (let [s (sample/collect cfg (peek history))
            new-evs (events/detect history s evs)
            s (cond-> s (seq new-evs) (assoc :events new-evs))
            evs (ring/push-all evs events/keep-n new-evs)
            history (ring/push history (:history cfg) s)]
        (on-sample history evs)
        (let [stopped (loop []
                        (let [left (- deadline (System/currentTimeMillis))]
                          (cond (stop?) true
                                (<= left 0) false
                                :else (do (Thread/sleep (min 100 left)) (recur)))))
              now (System/currentTimeMillis)
              next-deadline (if (> (- now deadline) interval)
                              (+ now interval)
                              (+ deadline interval))]
          (when-not stopped (recur history evs next-deadline)))))))

(defn- with-monitor
  "Lock, start macmon, open the record file; always clean up."
  [cfg body]
  (when-let [pid (lock/acquire!)]
    (die (str "bb-llm-monitor is already running (pid " pid "); lock " lock/lock-file)))
  (let [rec (when-let [f (:record cfg)]
              (record/open (if (= f :default) (record/default-file) f) (:json? cfg)))
        cleanup (fn [] (macmon/stop!) (some-> rec record/close!) (lock/release!))]
    (when (:macmon? cfg)
      (macmon/start! (:interval-ms cfg))
      (macmon/await-first! (+ (:interval-ms cfg) 1500)))
    (try (body rec)
         (finally (cleanup)))))

(defn- tty* [args]
  (let [cfg (config/load-config (dissoc (parse-args args) :file))]
    (with-monitor cfg
      (fn [rec]
        (let [term (tty/enter! (:graphics? cfg true))
              restored (atom false)
              restore! #(when (compare-and-set! restored false true) (tty/leave! term))
              size (atom (tty/term-size))
              tick (atom 0)
              quit (atom false)
              all-events? (atom false)]
          (.addShutdownHook (Runtime/getRuntime) (Thread. ^Runnable (fn [] (restore!) (lock/release!) (macmon/stop!))))
          (try
            (run-loop cfg
                      (fn [history evs]
                        (when rec (record/append! rec (peek history)))
                        (when (zero? (mod (swap! tick inc) 5)) (reset! size (tty/term-size)))
                        (let [[h w] @size
                              ;; e: show as many events as fit (charts give way)
                              event-n (if @all-events? (max 3 (- h 14)) 3)
                              ls (vec (tty/lines history {:width w :recording (:file rec)
                                                          :events evs :event-n event-n}))
                              ch (tty/charts history {:width w :height h :row (+ 2 (count ls)) :gfx (:gfx term)})]
                          (print (tty/frame (cond-> ls ch (conj (:label ch))) w (:escape ch))))
                        (flush))
                      (fn []
                        (case (tty/key-pressed)
                          (\q \Q) (reset! quit true)
                          (\e \E) (swap! all-events? not)
                          nil)
                        @quit))
            (finally (restore!)))))))
  (shutdown-agents))

(defn- record* [args]
  (let [opts (parse-args args)
        f (or (:file opts) (when (string? (:record opts)) (:record opts)) (record/default-file))
        cfg (config/load-config (-> opts (dissoc :file) (assoc :record f)))]
    (with-monitor cfg
      (fn [rec]
        (.addShutdownHook (Runtime/getRuntime) (Thread. ^Runnable (fn [] (record/close! rec) (lock/release!) (macmon/stop!))))
        (run-loop cfg (fn [history _] (record/append! rec (peek history))) (constantly false)))))
  (shutdown-agents))

(def once (usage-error once*))
(def tty (usage-error tty*))
(def record (usage-error record*))
