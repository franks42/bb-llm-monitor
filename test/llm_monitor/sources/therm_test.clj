(ns llm-monitor.sources.therm-test
  (:require [clojure.test :refer [deftest is]]
            [llm-monitor.sources.therm :as therm]))

(deftest nominal-fixtures
  (let [l (therm/parse-pressure-level (slurp "test/fixtures/thermalpressurelevel-nominal.txt"))
        p (therm/parse-pmset (slurp "test/fixtures/pmset-therm-normal.txt"))]
    (is (= :nominal (:level l)))
    (is (every? nil? (vals p)))
    (is (false? (therm/throttled? (merge l p))))))

(deftest heavy-and-limits
  (is (= :heavy (:level (therm/parse-pressure-level "com.apple.system.thermalpressurelevel 2\n"))))
  (is (true? (therm/throttled? {:level-n 2})))
  ;; format not yet seen on this Mac; replace with a captured heavy fixture
  (let [p (therm/parse-pmset "CPU Power notify\n\tCPU_Scheduler_Limit \t= 100\n\tCPU_Available_CPUs \t= 18\n\tCPU_Speed_Limit \t= 72\n")]
    (is (= 72 (:cpu-speed-limit p)))
    (is (true? (therm/throttled? p)))))
