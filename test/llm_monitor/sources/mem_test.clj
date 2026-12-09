(ns llm-monitor.sources.mem-test
  (:require [clojure.test :refer [deftest is]]
            [llm-monitor.sources.mem :as mem]))

(deftest sysctl-fixture
  (let [m (mem/parse-sysctl (slurp "test/fixtures/sysctl.txt"))]
    (is (= :normal (:pressure m)))
    (is (= 137438953472 (:total m)))
    (is (pos? (:swap-total m)))
    (is (<= (:swap-used m) (:swap-total m)))))

(deftest pressure-values
  (is (= :warning (:pressure (mem/parse-sysctl "2\ntotal = 0.00M  used = 0.00M  free = 0.00M\n1\n"))))
  (is (= :critical (:pressure (mem/parse-sysctl "4\ntotal = 0.00M  used = 0.00M  free = 0.00M\n1\n"))))
  (is (= 0 (:swap-used (mem/parse-sysctl "1\ntotal = 0.00M  used = 0.00M  free = 0.00M  (encrypted)\n1\n")))))

(deftest vm-stat-fixture
  (let [m (mem/parse-vm-stat (slurp "test/fixtures/vm_stat.txt"))]
    (is (every? #(pos-int? (get m %)) [:free :active :inactive :wired :compressed]))
    (is (zero? (mod (:wired m) 16384)))))
