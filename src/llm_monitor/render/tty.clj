(ns llm-monitor.render.tty
  "Terminal panel. `lines` is pure (history → strings with ANSI colors);
  `run` owns the terminal: alternate screen, hidden cursor, no echo, and
  restores all of it on exit, q, Ctrl-C or an exception."
  (:require [babashka.process :as p]
            [clojure.string :as str]))

;; --- ANSI

(def ^:private esc "\u001b[")
(defn- sgr [code s] (str esc code "m" s esc "0m"))
(def green (partial sgr "32"))
(def yellow (partial sgr "33"))
(def red (partial sgr "1;31"))
(def dim (partial sgr "2"))
(def bold (partial sgr "1"))

(defn strip-ansi [s] (str/replace s #"\u001b\[[0-9;?]*[a-zA-Z]" ""))

(defn visible-length
  "Length without ANSI escape sequences."
  [s]
  (count (strip-ansi s)))

;; --- formatting

(defn fmt-bytes [b]
  (cond
    (nil? b) "n/a"
    (< b 1024) (str b " B")
    (< b (* 1024 1024 1024)) (format "%.0f MB" (/ b 1048576.0))
    :else (format "%.1f GB" (/ b 1073741824.0))))

(defn fmt-num [x fmt] (if (number? x) (format fmt (double x)) "n/a"))

(defn fmt-tps [x]
  (cond (not (number? x)) "n/a"
        (>= x 1000) (format "%.1fk" (/ x 1000.0))
        :else (format "%.0f" (double x))))

(def ^:private ticks "▁▂▃▄▅▆▇█")

(defn sparkline
  "Unicode sparkline of the last width values (nil → space), scaled 0..max."
  [xs width]
  (let [xs (take-last width xs)
        mx (reduce max 0.0 (keep #(when (number? %) (double %)) xs))]
    (apply str
           (for [x xs]
             (cond (not (number? x)) " "
                   (zero? mx) (first ticks)
                   :else (nth ticks (min 7 (int (* 7.999 (/ (double x) mx))))))))))

(defn bar [frac width]
  (let [n (int (Math/round (* width (max 0.0 (min 1.0 (double (or frac 0)))))))]
    (str (apply str (repeat n "█")) (apply str (repeat (- width n) "░")))))

;; --- lines

(defn- omlx-lines [{:keys [omlx errors]} history spark-w]
  (if-not (:up? omlx)
    [(str (bold "oMLX ") (red "DOWN") "  " (dim (or (:omlx errors) "")))]
    (let [{:keys [version models default-model active waiting cache-efficiency gen-tps prefill-tps
                  admin? avg-gen-tps avg-prefill-tps mem-used mem-max prefilling]} omlx
          model (or (first models) (str (or default-model "-") (dim " (not loaded)")))
          gen-hist (map #(get-in % [:omlx :gen-tps]) history)
          mem-frac (when (and (number? mem-used) (number? mem-max) (pos? mem-max)) (/ (double mem-used) mem-max))
          mem-color (cond (nil? mem-frac) identity (> mem-frac 0.9) red (> mem-frac 0.75) yellow :else green)
          last-done (->> history reverse (keep #(get-in % [:omlx :completed])) (filter #(pos? (:requests % 0))) first)]
      [(str (bold "oMLX ") version "  " model
            "   active " (or active 0) "  waiting " (or waiting 0)
            "   cache " (fmt-num (some-> cache-efficiency (* 100)) "%.0f%%"))
       (if admin?
         (str "gen   " (bold (fmt-tps gen-tps)) " tok/s  " (green (sparkline gen-hist spark-w))
              "   prefill " (fmt-tps prefill-tps) " tok/s"
              (when-let [{:keys [processed total]} (first prefilling)]
                (str " " processed "/" total)))
         (str "gen   " (dim "live n/a (admin API: needs main key)") "   session avg "
              (fmt-tps avg-gen-tps) " gen / " (fmt-tps avg-prefill-tps) " prefill tok/s"))
       (str "      " (dim "last completed: ")
            (if last-done
              (str (:completion-tokens last-done) " out, " (:prompt-tokens last-done) " in, "
                   (:cached-tokens last-done) " cached")
              (dim "none yet")))
       (str "model mem " (fmt-bytes mem-used) " / " (fmt-bytes mem-max) "  "
            (mem-color (bar mem-frac 30)) "  " (fmt-num (some-> mem-frac (* 100)) "%.0f%%"))])))

(defn- mem-line [{:keys [mem errors]}]
  (if-not mem
    (str (bold "macOS ") (dim (str "memory n/a " (:mem errors))))
    (let [{:keys [pressure swap-used wired compressed free]} mem
          pcolor (case pressure :normal green :warning yellow :critical red yellow)]
      (str (bold "macOS ") "pressure " (pcolor (str/upper-case (name pressure)))
           "   swap " ((if (pos? (or swap-used 0)) yellow identity) (fmt-bytes swap-used))
           "   wired " (fmt-bytes wired) "  compressed " (fmt-bytes compressed) "  free " (fmt-bytes free)))))

(defn- therm-line [{:keys [therm errors]}]
  (if-not therm
    (str (bold "thermal ") (dim (str "n/a " (:therm errors))))
    (let [{:keys [level throttled? cpu-speed-limit]} therm
          lcolor (case level :nominal green :moderate yellow red)]
      (str (bold "thermal ") (lcolor (str/upper-case (name level)))
           (when cpu-speed-limit (str " (CPU limit " cpu-speed-limit "%)"))
           (when throttled? (str "   " (red "THROTTLED")))))))

(defn- hw-lines [{:keys [hw errors]} history spark-w]
  (if-not hw
    [(dim (str "hw    n/a: " (:hw errors)))]
    (let [{:keys [cpu-pct gpu-pct cpu-w gpu-w ane-w chip-w cpu-temp-c gpu-temp-c fans-rpm]} hw
          temp (some->> [cpu-temp-c gpu-temp-c] (filter number?) seq (apply max))
          tcolor (cond (nil? temp) identity (>= temp 95) red (>= temp 85) yellow :else identity)]
      [(str "CPU " (fmt-num cpu-pct "%3.0f%%") "  GPU " (fmt-num gpu-pct "%3.0f%%")
            "   CPU " (fmt-num cpu-w "%.1f W") "  GPU " (fmt-num gpu-w "%.1f W")
            "  ANE " (fmt-num ane-w "%.1f W") "  chip " (fmt-num chip-w "%.1f W"))
       (str "temp " (tcolor (str "CPU " (fmt-num cpu-temp-c "%.0f °C") "  GPU " (fmt-num gpu-temp-c "%.0f °C")))
            "  fans " (if (seq fans-rpm) (str/join "/" fans-rpm) "n/a") " rpm   "
            (dim "GPU ") (sparkline (map #(get-in % [:hw :gpu-pct]) history) spark-w))])))

(defn lines
  "Panel lines for the latest sample in history (a vector of samples)."
  [history {:keys [width recording] :or {width 100}}]
  (let [s (peek history)
        spark-w (max 10 (min 40 (- width 60)))]
    (concat
     (omlx-lines s history spark-w)
     [(mem-line s) (therm-line s)]
     (hw-lines s history spark-w)
     [(dim (str (java.time.LocalTime/ofInstant (java.time.Instant/ofEpochMilli (:ts s)) (java.time.ZoneId/systemDefault))
                "   q quit" (when recording (str "   recording → " (last (str/split recording #"/"))))))])))

;; --- terminal I/O

(defn- stty [& args]
  (try (-> (apply p/shell {:in :inherit :out :string :err :string} "stty" args) :out str/trim)
       (catch Exception _ nil)))

(defn term-size []
  (if-let [[_ r c] (some->> (stty "size") (re-find #"(\d+) (\d+)"))]
    [(parse-long r) (parse-long c)]
    [24 100]))

(defn fit
  "Cut a line to width columns; a cut line loses its colors (rare: narrow panes)."
  [l width]
  (if (<= (visible-length l) width) l (subs (strip-ansi l) 0 (max 0 width))))

(defn frame
  "One redraw: synchronized update, home, each line cut to width and cleared
  to its end, clear below."
  [ls width]
  (str esc "?2026h" esc "H"
       (str/join "\r\n" (map #(str (fit % width) esc "K") ls))
       esc "J" esc "?2026l"))

(defn enter! []
  (let [saved (stty "-g")]
    (stty "-icanon" "-echo" "min" "0" "time" "0")
    (print (str esc "?1049h" esc "?25l"))
    (flush)
    saved))

(defn leave! [saved]
  (print (str esc "?25h" esc "?1049l"))
  (flush)
  (when saved (stty saved)))

(defn key-pressed
  "A char typed since last call, or nil (non-blocking with -icanon min 0)."
  []
  (when (pos? (.available System/in))
    (char (.read System/in))))
