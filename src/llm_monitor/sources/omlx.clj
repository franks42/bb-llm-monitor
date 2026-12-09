(ns llm-monitor.sources.omlx
  "oMLX over HTTP GET (in-process, no child processes).
  - /api/status: server-wide totals. Totals change only when a request
    finishes (ServerMetrics.record_request_complete), so deltas between ticks
    say what completed, not what is running.
  - /admin/api/activity: live per-request rows (generating: tokens_per_second;
    prefilling: processed/total/speed). Needs the *main* API key (sub keys are
    refused) or skip_api_key_verification on a loopback bind; degrades to nil."
  (:require [babashka.http-client :as http]
            [cheshire.core :as json]
            [llm-monitor.keychain :as kc]
            [llm-monitor.util :as u]))

(def timeout-ms 800)

;; --- API key: read from the Keychain once; retry every 30 s while missing.

(defonce ^:private key-state (atom {:key nil :tried-at 0}))

(defn- api-key [svc]
  (let [{:keys [key tried-at]} @key-state
        now (System/currentTimeMillis)]
    (if (or key (< (- now tried-at) 30000))
      key
      (:key (reset! key-state {:key (kc/read-key svc) :tried-at now})))))

(def ^:private client
  "HTTP/1.1 only: the default HTTP/2 client sends `Upgrade: h2c` on plain http,
  which uvicorn logs as 'Unsupported upgrade request.' on every poll."
  (delay (http/client {:version :http1.1})))

(defn- get-json [url k]
  (let [resp (http/get url {:client @client
                            :headers (cond-> {"Accept" "application/json"}
                                       k (assoc "Authorization" (str "Bearer " k)))
                            :timeout timeout-ms
                            :throw false})]
    (if (= 200 (:status resp))
      (json/parse-string (:body resp) true)
      (throw (ex-info (str "HTTP " (:status resp)) {:status (:status resp)})))))

(defn- get-json*
  "get-json with a readable message when oMLX isn't listening."
  [url k]
  (try (get-json url k)
       (catch java.net.ConnectException _
         (throw (ex-info (str "not reachable at " url) {})))))

;; --- parsing

(defn parse-status
  "Kebab-case map from an /api/status body (keyword keys)."
  [b]
  {:up? (= "ok" (:status b))
   :version (:version b)
   :uptime-s (:uptime_seconds b)
   :models (vec (:loaded_models b))
   :models-loading (:models_loading b)
   :default-model (:default_model b)
   :active (:active_requests b)
   :waiting (:waiting_requests b)
   :total-requests (:total_requests b)
   :total-prompt-tokens (:total_prompt_tokens b)
   :total-completion-tokens (:total_completion_tokens b)
   :total-cached-tokens (:total_cached_tokens b)
   ;; oMLX reports a percentage (97.0); keep a fraction
   :cache-efficiency (some-> (:cache_efficiency b) (/ 100.0))
   :avg-prefill-tps (:avg_prefill_tps b)
   :avg-gen-tps (:avg_generation_tps b)
   :mem-used (:model_memory_used b)
   :mem-max (:model_memory_max b)
   :kernels (:custom_kernels b)
   :ane-prefill (:ane_prefill b)})

(defn parse-activity
  "Live rates from an /admin/api/activity body, summed over all models."
  [b]
  (let [models (get-in b [:active_models :models])
        gen (mapcat :generating models)
        pre (mapcat :prefilling models)
        sum (fn [k xs] (reduce + 0.0 (keep k xs)))]
    {:gen-tps (when (seq gen) (sum :tokens_per_second gen))
     :prefill-tps (when (seq pre) (sum :speed pre))
     :generating (count gen)
     :prefilling (mapv #(select-keys % [:processed :total :speed :eta]) pre)
     :memory-pressure (get-in b [:active_models :memory_pressure])}))

(defn completed-delta
  "What finished between two status maps, or nil when not comparable
  (first tick, or counters went backwards after a restart)."
  [prev cur]
  (let [ks [:total-requests :total-prompt-tokens :total-completion-tokens :total-cached-tokens]]
    (when (and prev (every? #(number? (get prev %)) ks) (every? #(number? (get cur %)) ks))
      (let [[r p c k] (map #(- (get cur %) (get prev %)) ks)]
        (when-not (some neg? [r p c k])
          {:requests r :prompt-tokens p :completion-tokens c :cached-tokens k})))))

;; --- collect

(def auth-backoff-ms
  "After the admin endpoint refuses us (401/403), wait this long before asking
  again: every refusal is a WARNING line in oMLX's log."
  (* 5 60 1000))

(defonce ^:private activity-state (atom {:refused-until 0}))

(defn- activity
  "[parsed-activity error]; skips the request while backing off."
  [omlx-url k]
  (let [now (System/currentTimeMillis)
        until (:refused-until @activity-state)]
    (if (< now until)
      [nil (str "admin API refused the key; retry in " (quot (- until now) 1000) " s")]
      (try
        [(parse-activity (get-json (str omlx-url "/admin/api/activity") k)) nil]
        (catch Exception e
          (when (#{401 403} (:status (ex-data e)))
            (swap! activity-state assoc :refused-until (+ now auth-backoff-ms)))
          [nil (u/error-message e)])))))

(defn collect
  "prev is the previous :omlx value (for deltas)."
  [{:keys [omlx-url keychain-service]} prev]
  (let [k (api-key keychain-service)
        redact #(kc/redact % k)
        [status s-err] (u/try-source (parse-status (get-json* (str omlx-url "/api/status") k)))]
    (if-not status
      {:value {:up? false}
       :error (redact (str "status: " s-err (when-not k " (no API key in Keychain)")))}
      (let [[act a-err] (activity omlx-url k)]
        {:value (cond-> (merge status act)
                  true (assoc :admin? (some? act))
                  true (assoc :completed (completed-delta prev status)))
         :error (when a-err (redact (str "activity: " a-err)))}))))
