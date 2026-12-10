(ns llm-monitor.events
  "Notable moments, found by comparing a new sample with the previous one.
  Pure: (detect history cur events) → new events, each
  {:ts ms :kind kw :level :info|:warn :msg string}. The loop keeps the last
  `keep-n`, the panel shows the newest, and each sample carries the events
  it raised so a recording explains its own dips."
  (:require [clojure.string :as str]))

(def keep-n 50)

(def swap-start-bps
  "Swap traffic (in + out) above this starts a 'swapping' episode..."
  (* 10 1024 1024))

(def swap-stop-bps
  "...and below this ends it (hysteresis, so one episode isn't many)."
  (* 1024 1024))

(def swap-grew-bytes
  "One tick growing swap by this much is its own event."
  (* 256 1024 1024))

(defn- gb [b] (format "%.1f GB" (/ (double b) 1073741824.0)))
(defn- mbps [b] (format "%.0f MB/s" (/ (double b) 1048576.0)))

(defn- ev [ts kind level msg] {:ts ts :kind kind :level level :msg msg})

(defn- last-of [events kinds]
  (->> events reverse (filter #(kinds (:kind %))) first))

(defn- swap-bps [s]
  (let [{:keys [swapin-bps swapout-bps]} (:mem s)]
    (when (or swapin-bps swapout-bps) (+ (or swapin-bps 0) (or swapout-bps 0)))))

(defn- omlx-events [prev cur events ts history]
  (let [p (:omlx prev) c (:omlx cur)]
    (concat
     (cond
       (and p (:up? p) (not (:up? c))) [(ev ts :omlx-down :warn "oMLX down")]
       (and p (not (:up? p)) (:up? c)) [(ev ts :omlx-up :info (str "oMLX up " (:version c)))])
     (when (and (:up? p) (:up? c))
       (let [before (set (:models p)) after (set (:models c))
             loading-since (:ts (last-of events #{:model-loading}))]
         (concat
          (when (and (zero? (or (:models-loading p) 0)) (pos? (or (:models-loading c) 0)))
            [(ev ts :model-loading :info "model loading…")])
          (for [m (sort (remove before after))]
            (ev ts :model-loaded :info
                (str "loaded " m
                     (when (and loading-since (> ts loading-since))
                       (format " in %.0f s" (/ (- ts loading-since) 1000.0))))))
          (for [m (sort (remove after before))]
            (ev ts :model-unloaded :info (str "unloaded " m))))))
     (when-let [{:keys [requests prompt-tokens completion-tokens cached-tokens]} (:completed c)]
       (when (pos? requests)
         (let [since (or (:ts (last-of events #{:request-done})) 0)
               peak (->> history (filter #(> (:ts %) since))
                         (keep #(get-in % [:omlx :gen-tps])) (reduce max 0.0))]
           [(ev ts :request-done :info
                (str (if (= 1 requests) "request done: " (str requests " requests done: "))
                     completion-tokens " out, " prompt-tokens " in"
                     (when (pos? (or cached-tokens 0)) (str " (" cached-tokens " cached)"))
                     (when (pos? peak) (format ", peak %.0f tok/s" peak))))]))))))

(defn- thermal-events [prev cur ts]
  (let [p (:therm prev) c (:therm cur)]
    (when (and p c)
      (concat
       (when (not= (:level p) (:level c))
         [(ev ts :thermal (if (#{:nominal} (:level c)) :info :warn)
              (str "thermal " (name (:level p)) " → " (name (:level c))))])
       (when (not= (boolean (:throttled? p)) (boolean (:throttled? c)))
         [(if (:throttled? c)
            (ev ts :throttle :warn (str "throttling"
                                        (when-let [l (:cpu-speed-limit c)] (str " (CPU limit " l "%)"))))
            (ev ts :throttle :info "throttling ended"))])))))

(defn- memory-events [prev cur events ts]
  (let [p (:mem prev) c (:mem cur)]
    (when (and p c)
      (let [bps (swap-bps cur)
            swapping? (= :swapping (:kind (last-of events #{:swapping :swapping-ended})))]
        (concat
         (when (and (:pressure p) (not= (:pressure p) (:pressure c)))
           [(ev ts :pressure (if (= :normal (:pressure c)) :info :warn)
                (str "memory pressure " (name (:pressure p)) " → " (name (:pressure c))))])
         (cond
           (and bps (not swapping?) (> bps swap-start-bps))
           [(ev ts :swapping :warn (str "swapping " (mbps bps) " (swap " (gb (or (:swap-used c) 0)) ")"))]
           (and bps swapping? (< bps swap-stop-bps))
           [(ev ts :swapping-ended :info (str "swapping stopped (swap " (gb (or (:swap-used c) 0)) ")"))])
         (let [a (:swap-used p) b (:swap-used c)]
           (when (and (number? a) (number? b) (>= (- b a) swap-grew-bytes))
             [(ev ts :swap-grew :warn (str "swap grew " (gb (- b a)) " to " (gb b)))])))))))

(defn detect
  "New events for sample cur, given the history before it (oldest first) and
  the events kept so far."
  [history cur events]
  (let [prev (peek history) ts (:ts cur)]
    (when prev
      (vec (concat (omlx-events prev cur events ts (conj history cur))
                   (thermal-events prev cur ts)
                   (memory-events prev cur events ts))))))

(defn fmt
  "One line: local time and message."
  [{:keys [ts msg]}]
  (str (-> (java.time.Instant/ofEpochMilli ts)
           (java.time.LocalTime/ofInstant (java.time.ZoneId/systemDefault))
           (.withNano 0))
       "  " (str/trim msg)))
