(ns llm-monitor.render.tty
  "Terminal panel. `lines` and `charts` are pure (history → strings);
  enter!/leave! own the terminal: alternate screen, hidden cursor, no echo,
  kitty-graphics probe; leave! restores all of it."
  (:require [babashka.process :as p]
            [clojure.string :as str]
            [llm-monitor.events :as events]
            [llm-monitor.render.kitty :as kitty]
            [llm-monitor.render.theme :as theme]))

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

(defn fmt-rate
  "Bytes per second, short: 0, 512 KB/s, 12 MB/s, 1.2 GB/s."
  [bps]
  (cond (not (number? bps)) "n/a"
        (< bps 1024) "0"
        (< bps 1048576) (format "%.0f KB/s" (/ bps 1024.0))
        (< bps 1073741824) (format "%.0f MB/s" (/ bps 1048576.0))
        :else (format "%.1f GB/s" (/ bps 1073741824.0))))

(defn- swap-line [{:keys [mem]} history spark-w]
  (when mem
    (let [{:keys [swap-used swap-total swapin-bps swapout-bps pagein-bps]} mem
          traffic (fn [s] (let [{:keys [swapin-bps swapout-bps]} (:mem s)]
                            (when (or swapin-bps swapout-bps) (+ (or swapin-bps 0) (or swapout-bps 0)))))
          now (traffic {:mem mem})
          color (cond (nil? now) identity
                      (> now events/swap-start-bps) red
                      (> now events/swap-stop-bps) yellow
                      :else identity)]
      (str (bold "swap  ") (fmt-bytes swap-used) " / " (fmt-bytes swap-total)
           "   " (color (str "in " (fmt-rate swapin-bps) "  out " (fmt-rate swapout-bps)))
           "  " (color (sparkline (map traffic history) spark-w))
           "   " (dim (str "page-ins " (fmt-rate pagein-bps)))))))

(defn- event-lines
  "The newest n events, newest last; warnings in yellow."
  [evs n]
  (if (empty? evs)
    [(dim "events: none yet")]
    (for [e (take-last n evs)]
      ((if (= :warn (:level e)) yellow dim) (events/fmt e)))))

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
  "Panel lines for the latest sample in history (a vector of samples), then
  the newest `event-n` events (default 3)."
  [history {:keys [width recording events event-n] :or {width 100 event-n 3}}]
  (let [s (peek history)
        spark-w (max 10 (min 40 (- width 60)))]
    (concat
     (omlx-lines s history spark-w)
     (remove nil? [(mem-line s) (swap-line s history spark-w) (therm-line s)])
     (hw-lines s history spark-w)
     (event-lines events event-n)
     [(dim (str (.withNano (java.time.LocalTime/ofInstant (java.time.Instant/ofEpochMilli (:ts s)) (java.time.ZoneId/systemDefault)) 0)
                "   q quit  e events" (when recording (str "   recording → " (last (str/split recording #"/"))))))])))

;; --- kitty charts (optional)

(def chart-rows 4)

(defn- double-up
  "Repeat each value twice: 2 px per sample, so a chart spans ~cols*cell-w/2 s."
  [xs]
  (mapcat #(vector % %) xs))

(defn charts
  "When graphics are on and there is room: {:label line, :images [...]}, two
  charts to show at row (1-based) of the screen (`render` places them). Left: live gen tok/s
  when the admin API answers, else GPU %. Right: CPU (orange) / GPU (green)
  temperature, 30–110 °C. Line colours are the theme's ANSI green and yellow,
  matching the labels, when the terminal reported them (gfx :theme)."
  [history {:keys [width height row gfx]}]
  (when (and (:kitty? gfx) (>= height (+ row chart-rows)) (>= width 40))
    (let [{:keys [cell-w cell-h]} gfx
          half (quot (- width 2) 2)
          pw (* half cell-w) ph (* chart-rows cell-h)
          admin? (get-in (peek history) [:omlx :admin?])
          left-xs (map #(get-in % (if admin? [:omlx :gen-tps] [:hw :gpu-pct])) history)
          left-max (if admin? (max 10.0 (reduce max 0.0 (filter number? left-xs))) 100.0)
          temp (fn [k] (map #(some-> (get-in % [:hw k]) (- 30)) history))
          cc (theme/chart-colors (:theme gfx))
          fill (:fill-alpha cc)
          left (-> (kitty/canvas pw ph) (kitty/baseline! (:baseline cc))
                   (kitty/series! (double-up left-xs) left-max (:green cc) :fill-alpha fill))
          right (-> (kitty/canvas pw ph) (kitty/baseline! (:baseline cc))
                    (kitty/series! (double-up (temp :gpu-temp-c)) 80.0 (:green cc) :fill-alpha fill)
                    (kitty/series! (double-up (temp :cpu-temp-c)) 80.0 (:yellow cc) :fill-alpha fill))]
      {:label (str (dim (format (str "%-" half "s") (if admin? (format "gen tok/s (0–%.0f)" left-max) "GPU % (0–100)")))
                   "  " (dim "temp °C (30–110): ") (sgr "33" "CPU") (dim " / ") (green "GPU"))
       :images [{:slot 0 :row row :col 1 :canvas left :cols half :rows chart-rows}
                {:slot 1 :row row :col (+ half 3) :canvas right :cols half :rows chart-rows}]})))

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

(defn- image-id
  "Two ids per chart slot, used in turn: the new image is placed before the
  old one is deleted, so a chart never blinks out between frames."
  [slot flip] (+ 1 (* 2 slot) (if flip 1 0)))

(defn render
  "Escape string for the next screen, and the state to pass next time.
  Writes only what changed: a full redraw (home, every line, clear below) the
  first time or when the size or line count changes; otherwise just the
  changed lines. A chart is re-sent only when its pixels changed. Returns
  [\"\" state] when nothing changed. state: {:lines :size :imgs {slot {:sum :id}}}."
  [state ls [h w] images]
  (let [;; never more lines than rows: a line past the bottom would scroll the
        ;; screen and every later cursor move would land one row off
        ls (mapv #(fit % w) (take (max 1 h) ls))
        full? (or (nil? state) (not= [h w] (:size state)) (not= (count ls) (count (:lines state))))
        text (if full?
               (str esc "H" (str/join "\r\n" (map #(str % esc "K") ls)) esc "J")
               (apply str (keep-indexed (fn [i l] (when (not= l (get-in state [:lines i]))
                                                    (str esc (inc i) ";1H" l esc "K")))
                                        ls)))
        old-imgs (:imgs state)
        img-steps (for [{:keys [slot row col canvas cols rows]} images
                        :let [sum [(kitty/checksum canvas) row col cols rows]
                              prev (get old-imgs slot)]]
                    (if (and (not full?) prev (= sum (:sum prev)))
                      {:slot slot :keep prev}
                      (let [id (image-id slot (= (:id prev) (image-id slot false)))]
                        {:slot slot :keep {:sum sum :id id}
                         :out (str esc row ";" col "H" (kitty/place canvas id cols rows)
                                   (when prev (kitty/delete-id (:id prev))))})))
        new-imgs (into {} (map (juxt :slot :keep)) img-steps)
        gone (for [[slot {:keys [id]}] old-imgs :when (not (contains? new-imgs slot))] (kitty/delete-id id))
        body (str text (apply str (keep :out img-steps)) (apply str gone))]
    [(if (str/blank? body) "" (str esc "?2026h" body esc "?2026l"))
     {:lines ls :size [h w] :imgs new-imgs}]))

(defn- probe-graphics
  "Ask the terminal (already in -icanon -echo min 0 mode) for its theme
  colours, kitty graphics support and cell size; waits up to 500 ms for the DA1 sentinel."
  []
  (print (str theme/query kitty/query))
  (flush)
  (let [deadline (+ (System/currentTimeMillis) 500)
        sb (StringBuilder.)]
    (loop []
      (while (pos? (.available System/in)) (.append sb (char (.read System/in))))
      (when (and (not (re-find #"\[\?[\d;]*c" (str sb))) (< (System/currentTimeMillis) deadline))
        (Thread/sleep 20)
        (recur)))
    (assoc (kitty/parse-reply (str sb)) :theme (theme/parse-reply (str sb)))))

(defn enter!
  "Raw-ish mode, alternate screen, hidden cursor. Returns {:saved stty-state
  :gfx {:kitty? :cell-w :cell-h}}; graphics? false skips the probe."
  [graphics?]
  (let [saved (stty "-g")]
    (stty "-icanon" "-echo" "min" "0" "time" "0")
    (print (str esc "?1049h" esc "?25l"))
    (flush)
    {:saved saved
     :gfx (if graphics? (probe-graphics) {:kitty? false})}))

(defn leave! [{:keys [saved gfx]}]
  (print (str (when (:kitty? gfx) kitty/delete-all) esc "?25h" esc "?1049l"))
  (flush)
  (when saved (stty saved)))

(defn key-pressed
  "A char typed since last call, or nil (non-blocking with -icanon min 0)."
  []
  (when (pos? (.available System/in))
    (char (.read System/in))))
