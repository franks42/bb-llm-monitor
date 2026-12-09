(ns llm-monitor.keychain
  "Reads the oMLX API key from the macOS Keychain. The key is never printed,
  logged or put into a sample or an error message."
  (:require [babashka.process :as p]
            [clojure.string :as str]))

(defn read-key
  "The password stored under generic-password service svc, or nil."
  [svc]
  (try
    (let [{:keys [exit out]} @(p/process ["security" "find-generic-password" "-s" svc "-w"]
                                         {:out :string :err :string})]
      (when (zero? exit)
        (not-empty (str/trim out))))
    (catch Exception _ nil)))

(defn redact
  "Replace every occurrence of the key in s."
  [s k]
  (if (and (string? s) (seq k)) (str/replace s k "<redacted>") s))
