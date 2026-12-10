(ns llm-monitor.render.tty-test
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is]]
            [llm-monitor.render.tty :as tty]))

(deftest sparkline
  (is (= "▁▄█" (tty/sparkline [0 50 100] 10)))
  (is (= " █" (tty/sparkline [nil 3] 10)))
  (is (= 3 (count (tty/sparkline (range 100) 3)))))

(deftest formatting
  (is (= "4.7k" (tty/fmt-tps 4700)))
  (is (= "118" (tty/fmt-tps 118.4)))
  (is (= "n/a" (tty/fmt-tps nil)))
  (is (= "1.5 GB" (tty/fmt-bytes (* 1.5 1024 1024 1024)))))

(def up-sample
  {:ts 1796800000000
   :omlx {:up? true :version "0.8.6rc1" :models ["Qwen4"] :active 1 :waiting 0 :cache-efficiency 0.97
          :admin? true :gen-tps 118.4 :prefill-tps 4700.0 :mem-used 49303441408 :mem-max 120000000000
          :completed {:requests 1 :prompt-tokens 200 :completion-tokens 30 :cached-tokens 100}}
   :mem {:pressure :normal :swap-used 0 :wired 1 :compressed 1 :free 1}
   :therm {:level :heavy :level-n 2 :throttled? true}
   :hw {:cpu-pct 34.0 :gpu-pct 97.0 :cpu-w 9.1 :gpu-w 38.5 :cpu-temp-c 82.0 :gpu-temp-c 80.0 :fans-rpm [2000 2100]}
   :errors {}})

(deftest panel
  (let [text (tty/strip-ansi (str/join "\n" (tty/lines [up-sample] {:width 100})))]
    (is (str/includes? text "118 tok/s"))
    (is (str/includes? text "4.7k"))
    (is (str/includes? text "cache 97%"))
    (is (str/includes? text "THROTTLED"))
    (is (str/includes? text "30 out, 200 in, 100 cached"))))

(deftest degraded
  (let [s {:ts 1796800000000 :omlx {:up? false} :mem nil :therm nil :hw nil
           :errors {:omlx "status: not reachable" :hw "not installed"}}
        text (tty/strip-ansi (str/join "\n" (tty/lines [s] {:width 100})))]
    (is (str/includes? text "DOWN"))
    (is (str/includes? text "n/a"))))

(deftest panel-fits-width
  (doseq [l (tty/lines [up-sample] {:width 100})]
    (is (<= (tty/visible-length l) 100) l)))

(deftest fit-cuts
  (is (= "abc" (tty/fit "abc" 10)))
  (is (= "ab" (tty/fit (tty/green "abc") 2))))

(deftest charts-only-with-graphics
  (let [h (vec (repeat 30 up-sample))
        opts {:width 100 :height 30 :row 12}]
    (is (nil? (tty/charts h (assoc opts :gfx {:kitty? false}))))
    (is (nil? (tty/charts h (assoc opts :height 12 :gfx {:kitty? true :cell-w 8 :cell-h 16}))) "no room")
    (let [{:keys [label escape]} (tty/charts h (assoc opts :gfx {:kitty? true :cell-w 8 :cell-h 16}))]
      (is (str/includes? (tty/strip-ansi label) "gen tok/s"))
      (is (str/includes? escape "\u001b_Ga=T,f=32,o=z,s=392,v=64,i=1"))
      (is (str/includes? escape ",i=2,")))))

(deftest swap-and-events
  (let [s (update up-sample :mem merge {:swap-used (* 15 1024 1024 1024) :swap-total (* 17 1024 1024 1024)
                                        :swapin-bps (* 20.0 1024 1024) :swapout-bps 0.0 :pagein-bps 2048.0})
        evs (for [i (range 5)] {:ts (+ 1796800000000 i) :kind :x :level (if (= i 4) :warn :info)
                                :msg (str "event " i)})
        ls (tty/lines [s] {:width 100 :events evs})
        text (tty/strip-ansi (str/join "\n" ls))]
    (is (str/includes? text "swap  15.0 GB / 17.0 GB   in 20 MB/s  out 0"))
    (is (str/includes? text "page-ins 2 KB/s"))
    (is (not (str/includes? text "event 1")) "only the newest 3 by default")
    (is (str/includes? text "event 2"))
    (is (str/includes? text "event 4"))
    (is (str/includes? (str/join "\n" (map tty/strip-ansi (tty/lines [s] {:events evs :event-n 10}))) "event 0"))
    (is (str/includes? (tty/strip-ansi (str/join "\n" (tty/lines [s] {}))) "events: none yet"))
    (doseq [l ls] (is (<= (tty/visible-length l) 100) l))))

(deftest rates
  (is (= "0" (tty/fmt-rate 10.0)))
  (is (= "512 KB/s" (tty/fmt-rate (* 512.0 1024))))
  (is (= "n/a" (tty/fmt-rate nil))))
