(ns llm-monitor.sample
  "One tick: query every source, build one EDN sample. Raw source responses
  never go into the sample."
  (:require [llm-monitor.sources.macmon :as macmon]
            [llm-monitor.sources.mem :as mem]
            [llm-monitor.sources.omlx :as omlx]
            [llm-monitor.sources.therm :as therm]))

(defn collect
  "prev is the previous sample (or nil)."
  [cfg prev]
  (let [results {:omlx (omlx/collect cfg (:omlx prev))
                 :mem (mem/collect)
                 :therm (therm/collect)
                 :hw (if (:macmon? cfg) (macmon/collect cfg) {:value nil :error "disabled"})}]
    (into {:ts (System/currentTimeMillis)
           :errors (into {} (keep (fn [[k r]] (when (:error r) [k (:error r)]))) results)}
          (map (fn [[k r]] [k (:value r)]))
          results)))
