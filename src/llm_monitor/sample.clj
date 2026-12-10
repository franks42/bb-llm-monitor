(ns llm-monitor.sample
  "One tick: query every source, build one EDN sample. Raw source responses
  never go into the sample."
  (:require [llm-monitor.sources.macmon :as macmon]
            [llm-monitor.sources.mem :as mem]
            [llm-monitor.sources.omlx :as omlx]
            [llm-monitor.sources.therm :as therm]))

(defn- with-mem-rates
  "Add swap/paging rates (bytes/s) to the mem result, from the previous sample."
  [r prev now]
  (if (:value r)
    (update r :value merge (mem/rates (:mem prev) (:value r) (some->> (:ts prev) (- now))))
    r))

(defn collect
  "prev is the previous sample (or nil)."
  [cfg prev]
  (let [now (System/currentTimeMillis)
        results {:omlx (omlx/collect cfg (:omlx prev))
                 :mem (with-mem-rates (mem/collect) prev now)
                 :therm (therm/collect)
                 :hw (if (:macmon? cfg) (macmon/collect cfg) {:value nil :error "disabled"})}]
    (into {:ts now
           :errors (into {} (keep (fn [[k r]] (when (:error r) [k (:error r)]))) results)}
          (map (fn [[k r]] [k (:value r)]))
          results)))
