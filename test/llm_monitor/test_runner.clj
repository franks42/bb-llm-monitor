(ns llm-monitor.test-runner
  (:require [clojure.test :as t]
            [llm-monitor.sources.macmon-test]
            [llm-monitor.sources.mem-test]
            [llm-monitor.sources.omlx-test]
            [llm-monitor.sources.therm-test]
            [llm-monitor.ring-test]))

(defn run []
  (let [{:keys [fail error]} (t/run-tests 'llm-monitor.sources.macmon-test
                                          'llm-monitor.sources.mem-test
                                          'llm-monitor.sources.omlx-test
                                          'llm-monitor.sources.therm-test
                                          'llm-monitor.ring-test)]
    (System/exit (if (zero? (+ fail error)) 0 1))))
