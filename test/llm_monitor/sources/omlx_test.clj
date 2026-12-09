(ns llm-monitor.sources.omlx-test
  "Synthetic fixtures (built from omlx 0.8.6rc1 server.py / admin/routes.py) plus real
  captures from the dev oMLX (idle, loaded, generating, prefilling)."
  (:require [cheshire.core :as json]
            [clojure.test :refer [deftest is]]
            [llm-monitor.sources.omlx :as omlx]))

(defn- fixture [f] (json/parse-string (slurp (str "test/fixtures/" f)) true))

(deftest status
  (let [s (omlx/parse-status (fixture "omlx-status.synthetic.json"))]
    (is (:up? s))
    (is (= ["Qwen4-35B-A3B-oQ6e-mtp"] (:models s)))
    (is (= 0.97 (:cache-efficiency s)))
    (is (= 120000000000 (:mem-max s)))))

(deftest status-real-idle
  ;; captured 2026-12-08 from the dev instance (127.0.0.1:8124), no model loaded
  (let [s (omlx/parse-status (fixture "omlx-status.idle.json"))]
    (is (:up? s))
    (is (= "0.8.6rc1" (:version s)))
    (is (= [] (:models s)))
    (is (= 0.0 (:cache-efficiency s)))
    (is (pos-int? (:mem-max s)))))

(deftest activity
  (let [a (omlx/parse-activity (fixture "omlx-activity.synthetic.json"))]
    (is (= 117.5 (:gen-tps a)))
    (is (= 4650.0 (:prefill-tps a)))
    (is (= 1 (:generating a)))
    (is (= [{:processed 8192 :total 30000 :speed 4650.0 :eta 4.7}] (:prefilling a))))
  (is (nil? (:gen-tps (omlx/parse-activity {:active_models {:models []}})))))

(deftest deltas
  (let [a {:total-requests 1 :total-prompt-tokens 100 :total-completion-tokens 10 :total-cached-tokens 50}
        b {:total-requests 2 :total-prompt-tokens 300 :total-completion-tokens 40 :total-cached-tokens 150}]
    (is (= {:requests 1 :prompt-tokens 200 :completion-tokens 30 :cached-tokens 100} (omlx/completed-delta a b)))
    (is (nil? (omlx/completed-delta nil b)))
    (is (nil? (omlx/completed-delta b a)) "restart: counters went backwards")))

(deftest activity-real-captures
  ;; captured from the dev oMLX (Qwen4) on 2026-12-09
  (let [g (omlx/parse-activity (fixture "omlx-activity.generating.json"))
        p (omlx/parse-activity (fixture "omlx-activity.prefilling.json"))]
    (is (= 1 (:generating g)))
    (is (< 135 (:gen-tps g) 136))
    (is (nil? (:prefill-tps g)))
    (is (= 0 (:generating p)))
    (is (= 3754.5 (:prefill-tps p)))
    (is (= [{:processed 40960 :total 45204 :speed 3754.5 :eta 1.1}] (:prefilling p)))
    (is (= "ok" (get-in g [:memory-pressure :pressure_level])))))

(deftest status-real-loaded
  (let [s (omlx/parse-status (fixture "omlx-status.loaded.json"))]
    (is (= ["Qwen4-35B-A3B-oQ6e-mtp"] (:models s)))
    (is (= 2 (:total-requests s)))
    (is (= 1678 (:total-completion-tokens s)))
    (is (pos? (:avg-gen-tps s)))))
