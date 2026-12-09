(ns llm-monitor.config
  (:require [babashka.fs :as fs]
            [clojure.edn :as edn]))

(def defaults
  {:omlx-url "http://127.0.0.1:8123"
   :keychain-service "omlx-api-key"
   :interval-ms 1000
   :history 600
   :macmon? true
   :web-port 8130})

(def config-file (str (fs/home) "/.config/bb-llm-monitor/config.edn"))

(defn load-config
  "Defaults merged with ~/.config/bb-llm-monitor/config.edn (if present) and
  then with overrides (e.g. from command-line flags)."
  ([] (load-config {}))
  ([overrides]
   (merge defaults
          (when (fs/exists? config-file) (edn/read-string (slurp config-file)))
          overrides)))
