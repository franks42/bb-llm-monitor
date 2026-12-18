(ns llm-monitor.render.theme-test
  (:require [clojure.test :refer [deftest is]]
            [llm-monitor.render.theme :as theme]))

(def rex-light
  "Rex 1.0.1's real replies (light theme), then kitty OK and DA1."
  (str "\u001b]10;rgb:1f1f/2323/2828\u001b\\" "\u001b]11;rgb:ffff/ffff/ffff\u001b\\"
       "\u001b]4;2;rgb:1a1a/7f7f/3737\u001b\\" "\u001b]4;3;rgb:9a9a/6767/0000\u0007"
       "\u001b_Gi=31;OK\u001b\\" "\u001b[?62;22c"))

(deftest parses-replies
  (is (= {:fg [31 35 40] :bg [255 255 255] :green [26 127 55] :yellow [154 103 0]}
         (theme/parse-reply rex-light)))
  (is (= {:bg [255 0 0]} (theme/parse-reply "\u001b]11;rgb:f/0/0\u001b\\")) "short components scale")
  (is (= {} (theme/parse-reply "\u001b[?62c")) "no answer"))

(deftest chart-colors-follow-theme
  (let [t (theme/parse-reply rex-light)
        c (theme/chart-colors t)]
    (is (theme/light? t))
    (is (= [26 127 55] (:green c)))
    (is (= [154 103 0] (:yellow c)))
    (is (= [177 178 180] (:baseline c)))
    (is (= 45 (:fill-alpha c))))
  (is (= {:green [80 200 120] :yellow [240 160 60] :baseline [128 128 128] :fill-alpha 60}
         (theme/chart-colors {})) "dark defaults when the terminal is silent"))
