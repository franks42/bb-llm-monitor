(ns llm-monitor.main-test
  (:require [clojure.test :refer [deftest is]]
            [llm-monitor.main :as main]))

(deftest args
  (is (= {} (main/parse-args [])))
  (is (= {:omlx-url "http://x" :interval-ms 500} (main/parse-args ["--url" "http://x" "--interval" "500"])))
  (is (= {:record :default} (main/parse-args ["--record"])))
  (is (= {:record :default :json? true} (main/parse-args ["--record" "--json"])))
  (is (= {:record "f.edn"} (main/parse-args ["--record" "f.edn"])))
  (is (= {:file "out.jsonl"} (main/parse-args ["out.jsonl"])))
  (is (thrown? clojure.lang.ExceptionInfo (main/parse-args ["--bogus"]))))
