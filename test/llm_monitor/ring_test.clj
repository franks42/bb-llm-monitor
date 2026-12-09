(ns llm-monitor.ring-test
  (:require [clojure.test :refer [deftest is]]
            [llm-monitor.ring :as ring]))

(deftest push-caps
  (is (= [1] (ring/push nil 3 1)))
  (is (= [2 3 4] (reduce #(ring/push %1 3 %2) [] [1 2 3 4]))))
