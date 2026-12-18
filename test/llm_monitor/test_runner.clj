(ns llm-monitor.test-runner
  (:require [clojure.test :as t]
            [llm-monitor.events-test]
            [llm-monitor.main-test]
            [llm-monitor.render.kitty-test]
            [llm-monitor.render.theme-test]
            [llm-monitor.render.tty-test]
            [llm-monitor.ring-test]
            [llm-monitor.sources.macmon-test]
            [llm-monitor.sources.mem-test]
            [llm-monitor.sources.omlx-test]
            [llm-monitor.sources.therm-test]
            [llm-monitor.state-test]))

(def test-nses
  '[llm-monitor.events-test llm-monitor.main-test llm-monitor.render.kitty-test llm-monitor.render.theme-test llm-monitor.render.tty-test llm-monitor.ring-test
    llm-monitor.sources.macmon-test llm-monitor.sources.mem-test
    llm-monitor.sources.omlx-test llm-monitor.sources.therm-test llm-monitor.state-test])

(defn run []
  (let [{:keys [fail error]} (apply t/run-tests test-nses)]
    (System/exit (if (zero? (+ fail error)) 0 1))))
