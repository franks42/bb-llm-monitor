(ns llm-monitor.events-test
  (:require [clojure.test :refer [deftest is testing]]
            [llm-monitor.events :as ev]))

(def mb (* 1024 1024))

(defn- sample [ts & {:as m}]
  (merge {:ts ts
          :omlx {:up? true :version "0.8.6rc1" :models [] :models-loading 0}
          :mem {:pressure :normal :swap-used (* 1000 mb) :swapin-bps 0.0 :swapout-bps 0.0}
          :therm {:level :nominal :throttled? false}}
         m))

(defn- kinds [evs] (mapv :kind evs))

(deftest first-tick-has-no-events
  (is (empty? (ev/detect [] (sample 1000) []))))

(deftest omlx-and-models
  (let [s0 (sample 1000)
        loading (assoc-in s0 [:omlx :models-loading] 1)
        loaded (sample 11000 :omlx {:up? true :models ["Qwen4"] :models-loading 0})
        e1 (ev/detect [s0] (assoc loading :ts 1000) [])
        e2 (ev/detect [loading] loaded e1)]
    (is (= [:model-loading] (kinds e1)))
    (is (= [:model-loaded] (kinds e2)))
    (is (= "loaded Qwen4 in 10 s" (:msg (first e2))))
    (is (= [:model-unloaded] (kinds (ev/detect [loaded] (sample 12000) [])))))
  (is (= [:omlx-down] (kinds (ev/detect [(sample 1)] (sample 2 :omlx {:up? false}) []))))
  (is (= [:omlx-up] (kinds (ev/detect [(sample 1 :omlx {:up? false})] (sample 2) [])))))

(deftest request-done-with-peak
  (let [busy (sample 1000 :omlx {:up? true :models ["Q"] :gen-tps 140.0})
        done (sample 2000 :omlx {:up? true :models ["Q"] :gen-tps nil
                                 :completed {:requests 1 :prompt-tokens 44 :completion-tokens 600
                                             :cached-tokens 0}})
        [e] (ev/detect [busy] done [])]
    (is (= :request-done (:kind e)))
    (is (= "request done: 600 out, 44 in, peak 140 tok/s" (:msg e)))))

(deftest thermal
  (let [hot (sample 2 :therm {:level :heavy :throttled? true :cpu-speed-limit 80})]
    (is (= [:thermal :throttle] (kinds (ev/detect [(sample 1)] hot []))))
    (is (= [:warn :warn] (mapv :level (ev/detect [(sample 1)] hot []))))
    (is (= [:thermal :throttle] (kinds (ev/detect [hot] (sample 3) []))))
    (is (= :info (:level (second (ev/detect [hot] (sample 3) [])))))))

(deftest swapping-has-hysteresis
  (let [busy #(sample % :mem {:pressure :normal :swap-used (* 1000 mb) :swapin-bps (* 20.0 mb) :swapout-bps 0.0})
        mid #(sample % :mem {:pressure :normal :swap-used (* 1000 mb) :swapin-bps (* 5.0 mb) :swapout-bps 0.0})
        e1 (ev/detect [(sample 1)] (busy 2) [])]
    (is (= [:swapping] (kinds e1)))
    (testing "still swapping: no repeat"
      (is (empty? (ev/detect [(busy 2)] (busy 3) e1))))
    (testing "between thresholds: no change"
      (is (empty? (ev/detect [(busy 3)] (mid 4) e1))))
    (is (= [:swapping-ended] (kinds (ev/detect [(mid 4)] (sample 5) e1))))))

(deftest swap-growth-and-pressure
  (let [grown (sample 2 :mem {:pressure :warning :swap-used (* 1300 mb) :swapin-bps 0.0 :swapout-bps 0.0})]
    (is (= [:pressure :swap-grew] (kinds (ev/detect [(sample 1)] grown []))))))

(deftest fmt-line
  (is (re-matches #"\d\d:\d\d(:\d\d)?  hello" (ev/fmt {:ts 0 :msg "hello "}))))
