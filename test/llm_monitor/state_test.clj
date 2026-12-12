(ns llm-monitor.state-test
  (:require [babashka.fs :as fs]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [llm-monitor.state :as state]))

(def sample
  {:ts 1000
   :omlx {:up? true :version "0.8.6" :models ["Qwen4"] :active 1 :waiting 0
          :admin? true :gen-tps 141.234 :prefill-tps 0.0 :mem-used 30 :mem-max 60}
   :mem {:pressure :normal :swap-used 1073741824 :swap-total 2147483648
         :swapin-bps 2048 :swapout-bps 0}
   :therm {:level :nominal :throttled? false}
   :hw {:cpu-pct 12.34 :gpu-pct 88.88 :sys-w 150.04}})

(deftest round-trip
  (let [dir (fs/create-temp-dir)
        f (str dir "/state.json")
        evs [{:ts 1000 :kind :request-done :level :info :msg "request done"}]]
    (state/write! f (state/snapshot sample evs 1000))
    (let [snap (state/read-state f)]
      (is (= :normal (get-in snap [:sample :mem :pressure])))
      (is (= :nominal (get-in snap [:sample :therm :level])))
      (is (= [:request-done :info] ((juxt :kind :level) (first (:events snap)))))
      (is (false? (:stale? snap)) "this process wrote it just now"))
    (testing "no temp files left behind"
      (is (= ["state.json"] (map (comp str fs/file-name) (fs/list-dir dir)))))
    (state/remove! f)
    (is (not (fs/exists? f)))
    (is (nil? (state/read-state f)))))

(deftest staleness
  (let [alive (constantly true) dead (constantly false)]
    (is (not (state/stale? {:pid 1 :written-at 10000 :interval-ms 1000} 12000 alive)))
    (is (state/stale? {:pid 1 :written-at 10000 :interval-ms 1000} 16000 alive) "older than 5 s")
    (is (not (state/stale? {:pid 1 :written-at 10000 :interval-ms 2000} 19000 alive)) "5 ticks of 2 s")
    (is (state/stale? {:pid 1 :written-at 10000 :interval-ms 1000} 10001 dead) "writer gone")
    (is (state/stale? {:written-at 10000} 10001 alive) "no pid")))

(deftest summary-and-text
  (let [s (state/summary sample)]
    (is (= 141.2 (get-in s [:omlx :gen-tps])))
    (is (true? (get-in s [:omlx :live?])))
    (is (= :normal (get-in s [:health :mem-pressure])))
    (let [txt (str/join "\n" (remove nil? (state/text-lines s "running monitor (pid 1)")))]
      (is (str/includes? txt "Qwen4"))
      (is (str/includes? txt "gen 141.2 tok/s"))
      (is (str/includes? txt "swap 1.0 GB / 2.0 GB  in 2 KB/s  out 0"))
      (is (str/includes? txt "thermal nominal")))
    (is (= {:up? false} (:omlx (state/summary {:omlx {:up? false}}))))
    (is (str/includes? (first (state/text-lines (state/summary {:omlx {:up? false}}) "x")) "down"))))
