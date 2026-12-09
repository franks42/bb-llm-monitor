(ns llm-monitor.main
  (:require [clojure.pprint :as pp]
            [llm-monitor.config :as config]
            [llm-monitor.sample :as sample]))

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
    (pp/pprint (sample/collect cfg nil))))
