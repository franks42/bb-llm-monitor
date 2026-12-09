(ns llm-monitor.lock
  "One polling monitor per machine: a pid file in the state dir."
  (:require [babashka.fs :as fs]
            [clojure.string :as str]
            [llm-monitor.record :as record]))

(def lock-file (str record/state-dir "/monitor.lock"))

(defn- alive? [pid]
  (let [h (java.lang.ProcessHandle/of pid)]
    (and (.isPresent h) (.isAlive ^java.lang.ProcessHandle (.get h)))))

(defn holder
  "Pid of a live monitor holding the lock, or nil."
  []
  (when (fs/exists? lock-file)
    (let [pid (some-> (slurp lock-file) str/trim parse-long)]
      (when (and pid (not= pid (.pid (java.lang.ProcessHandle/current))) (alive? pid)) pid))))

(defn acquire!
  "Take the lock; returns nil, or the pid of the monitor already running."
  []
  (or (holder)
      (do (fs/create-dirs record/state-dir)
          (spit lock-file (str (.pid (java.lang.ProcessHandle/current))))
          nil)))

(defn release! []
  (when (and (fs/exists? lock-file)
             (= (str (.pid (java.lang.ProcessHandle/current))) (str/trim (slurp lock-file))))
    (fs/delete-if-exists lock-file)))
