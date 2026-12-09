(ns llm-monitor.main
  (:require [clojure.pprint :as pp]
            [llm-monitor.config :as config]
            [llm-monitor.sample :as sample]
            [llm-monitor.sources.macmon :as macmon]))

(defn- parse-args
  "--url URL overrides :omlx-url."
  [args]
  (loop [[a b & more :as args] args, opts {}]
    (cond
      (empty? args) opts
      (= a "--url") (recur more (assoc opts :omlx-url b))
      :else (throw (ex-info (str "unknown argument: " a) {})))))

(defn once [args]
  (let [cfg (config/load-config (parse-args args))]
    (when (:macmon? cfg)
      (macmon/start! (:interval-ms cfg))
      (macmon/await-first! (+ (:interval-ms cfg) 1500)))
    (try
      (pp/pprint (sample/collect cfg nil))
      (finally
        (macmon/stop!)
        (shutdown-agents)))))
