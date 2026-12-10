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

(deftest swap-counters
  ;; vm_stat counts pages; kept as bytes (page size 16384)
  (let [m (mem/parse-vm-stat (slurp "test/fixtures/vm_stat.txt"))]
    (is (= (* 16384 9493367) (:swapins m)))
    (is (= (* 16384 13039445) (:swapouts m)))
    (is (= (* 16384 426947541) (:pageins m)))
    (is (= (* 16384 90778) (:pageouts m)))))

(deftest swap-rates
  (let [r (mem/rates {:swapins 0 :swapouts 1000 :pageins 0 :pageouts 0}
                     {:swapins 2048 :swapouts 1000 :pageins 512 :pageouts 0}
                     2000)]
    (is (= 1024.0 (:swapin-bps r)))
    (is (= 0.0 (:swapout-bps r)))
    (is (= 256.0 (:pagein-bps r))))
  (is (nil? (:swapin-bps (mem/rates nil {:swapins 5} 1000))) "first tick")
  (is (nil? (:swapin-bps (mem/rates {:swapins 9} {:swapins 5} 1000))) "counter reset"))
