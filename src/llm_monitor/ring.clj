(ns llm-monitor.ring)

(defn push
  "Append x to vector buf, keeping at most n items."
  [buf n x]
  (let [buf (conj (or buf []) x)
        extra (- (count buf) n)]
    (if (pos? extra) (subvec buf extra) buf)))

(defn push-all
  "Append every x in xs to vector buf, keeping at most n items."
  [buf n xs]
  (reduce #(push %1 n %2) (or buf []) xs))
