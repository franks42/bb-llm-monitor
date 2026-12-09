(ns llm-monitor.record
  "Append one sample per line: JSON for .json/.jsonl files or --json, else EDN.
  Samples hold no secrets (raw responses and the API key never enter them)."
  (:require [babashka.fs :as fs]
            [cheshire.core :as json]
            [clojure.string :as str]))

(def state-dir (str (fs/home) "/.local/state/bb-llm-monitor"))

(defn default-file []
  (str state-dir "/"
       (-> (java.time.LocalDateTime/now) (.withNano 0) str (str/replace ":" "-"))
       ".jsonl"))

(defn json-file? [f] (boolean (re-find #"\.jsonl?$" (str f))))

(defn open
  "Writer for appending to f (parent dirs created). json? forces JSON."
  [f json?]
  (some-> (fs/parent (fs/absolutize f)) fs/create-dirs)
  {:file (str f)
   :json? (or json? (json-file? f))
   :writer (java.io.FileWriter. (str f) true)})

(defn append! [{:keys [writer json?]} sample]
  (.write ^java.io.Writer writer (str (if json? (json/generate-string sample) (pr-str sample)) "\n"))
  (.flush ^java.io.Writer writer))

(defn close! [{:keys [writer]}] (some-> ^java.io.Writer writer .close))
