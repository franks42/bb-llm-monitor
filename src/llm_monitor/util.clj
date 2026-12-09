(ns llm-monitor.util
  "Small helpers: run read-only commands, parse numbers."
  (:require [babashka.process :as p]
            [clojure.string :as str]))

(defn sh-out
  "Run argv (a read-only command), return its stdout. Throws ex-info on a
  non-zero exit or a missing program."
  [& argv]
  (let [{:keys [exit out err]} @(p/process (vec argv) {:out :string :err :string})]
    (if (zero? exit)
      out
      (throw (ex-info (str (first argv) " exited " exit ": " (str/trim (or err "")))
                      {:argv (vec argv) :exit exit})))))

(defn parse-long* [s] (some-> s str/trim parse-long))
(defn parse-double* [s] (some-> s str/trim parse-double))

(defn error-message [e]
  (or (ex-message e) (.getSimpleName (class e))))

(defmacro try-source
  "Evaluate body; on exception return [nil message] instead of [value nil]."
  [& body]
  `(try [(do ~@body) nil]
        (catch Exception e# [nil (error-message e#)])))
