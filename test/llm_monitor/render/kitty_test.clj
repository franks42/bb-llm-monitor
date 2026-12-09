(ns llm-monitor.render.kitty-test
  (:require [clojure.test :refer [deftest is]]
            [llm-monitor.render.kitty :as k]))

(deftest reply-parsing
  ;; captured from a Rex pane 2026-12-08: graphics OK, 16x8 px cells, DA1
  (is (= {:kitty? true :cell-w 8 :cell-h 16}
         (k/parse-reply "\u001b_Gi=31;OK\u001b\\\u001b[6;16;8t\u001b[?62;22c")))
  (is (false? (:kitty? (k/parse-reply "\u001b[?62;22c"))) "DA1 only")
  (is (false? (:kitty? (k/parse-reply ""))) "no answer"))

(deftest place-chunks
  (let [c (k/canvas 300 200)
        _ (k/series! c (repeatedly 300 #(rand-int 100)) 100.0 [1 2 3])
        e (k/place c 7 20 3)]
    (is (.startsWith ^String e "\u001b_Ga=T,f=32,o=z,s=300,v=200,i=7,p=1,c=20,r=3,C=1,q=2,"))
    (is (.endsWith ^String e "\u001b\\"))))

(deftest png
  (let [bs (k/png-bytes (k/canvas 4 3))]
    (is (= [-119 80 78 71] (take 4 bs)))))
