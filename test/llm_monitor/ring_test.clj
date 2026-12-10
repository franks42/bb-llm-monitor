(ns llm-monitor.ring-test
  (:require [clojure.test :refer [deftest is]]
            [llm-monitor.ring :as ring]))

(deftest push-caps
  (is (= [1] (ring/push nil 3 1)))
  (is (= [2 3 4] (reduce #(ring/push %1 3 %2) [] [1 2 3 4]))))

(deftest push-all-keeps-n
  (is (= [3 4 5] (ring/push-all [1 2] 3 [3 4 5])))
  (is (= [1] (ring/push-all nil 3 [1]))))
