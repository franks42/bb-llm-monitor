(ns llm-monitor.render.theme
  "The terminal's own colours, so charts match the theme (light or dark).
  Asked with OSC 10 (text), 11 (background) and 4;N (ANSI colour N); Rex,
  Ghostty and most xterm-likes answer `ESC ] 11 ; rgb:RRRR/GGGG/BBBB ST`.
  The panel's text already uses ANSI colours, which the terminal maps to its
  theme; only the RGB charts need this.")

(def query
  "Ask for text, background, ANSI green (2) and yellow (3). Send before a DA1
  sentinel so all replies arrive before it."
  (str "\u001b]10;?\u001b\\" "\u001b]11;?\u001b\\" "\u001b]4;2;?\u001b\\" "\u001b]4;3;?\u001b\\"))

(defn- channel
  "One rgb: component (1–4 hex digits, scaled to 0–255)."
  [^String h]
  (let [v (Long/parseLong h 16)
        mx (dec (bit-shift-left 1 (* 4 (count h))))]
    (Math/round (* 255.0 (/ (double v) mx)))))

(defn- rgb [r g b] (mapv channel [r g b]))

(def ^:private reply-re
  #"\u001b\](10|11|4;(\d+));rgb:([0-9a-fA-F]{1,4})/([0-9a-fA-F]{1,4})/([0-9a-fA-F]{1,4})")

(defn parse-reply
  "{:fg :bg :green :yellow} ([r g b] each) from whatever the terminal answered;
  keys missing when it didn't answer."
  [s]
  (reduce (fn [m [_ which n r g b]]
            (let [k (case which "10" :fg "11" :bg (case n "2" :green "3" :yellow nil))]
              (cond-> m k (assoc k (rgb r g b)))))
          {}
          (re-seq reply-re (str s))))

(defn mix
  "Colour a moved toward b by t (0–1)."
  [a b t]
  (mapv #(Math/round (+ (* (- 1.0 t) %1) (* t %2))) a b))

(defn light? [{:keys [bg]}]
  (boolean (and bg (> (+ (* 0.299 (bg 0)) (* 0.587 (bg 1)) (* 0.114 (bg 2))) 128))))

(defn chart-colors
  "Colours for the charts: the theme's green and yellow (the same ones the
  text labels use), a baseline between text and background; dark-theme
  defaults when the terminal didn't say."
  [{:keys [fg bg green yellow] :as theme}]
  {:green (or green [80 200 120])
   :yellow (or yellow [240 160 60])
   :baseline (if (and fg bg) (mix bg fg 0.35) [128 128 128])
   :fill-alpha (if (light? theme) 45 60)})
