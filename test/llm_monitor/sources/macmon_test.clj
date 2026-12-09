(ns llm-monitor.sources.macmon-test
  (:require [cheshire.core :as json]
            [clojure.string :as str]
            [clojure.test :refer [deftest is]]
            [llm-monitor.sources.macmon :as macmon]))

(deftest pipe-fixture
  ;; captured 2026-12-08 with macmon 0.12.2 on the M5 Max, near idle
  (let [line (first (str/split-lines (slurp "test/fixtures/macmon-pipe.jsonl")))
        m (macmon/parse-line (json/parse-string line true))]
    (is (< 0 (:cpu-pct m) 100))
    (is (< 0 (:gpu-pct m) 100))
    (is (pos? (:chip-w m)))
    (is (< 20 (:cpu-temp-c m) 110))
    (is (= 2 (count (:fans-rpm m))))
    (is (int? (:mem-pressure-pct m)))))
