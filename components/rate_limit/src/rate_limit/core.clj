(ns rate-limit.core
  "In-memory, fixed-window rate limits. Each key (e.g. `login:ip:1.2.3.4`)
  counts its hits in the current window.")

(def ^:private prune-threshold 10000)

(defonce ^:private windows (atom {}))

(defn- live? [now-ms {:keys [start window-ms]}]
  (< (- now-ms start) window-ms))

(defn- prune [m now-ms]
  (if (< (count m) prune-threshold)
    m
    (into {} (filter #(live? now-ms (val %))) m)))

(defn- hit [m k window-ms now-ms]
  (let [entry (get m k)]
    (assoc (prune m now-ms)
           k
           (if (and entry (live? now-ms entry))
             (update entry :hits inc)
             {:start now-ms :window-ms window-ms :hits 1}))))

(defn allow!
  "Records a hit on `k` and returns true while `k` has had at most `limit`
  hits in its current window of `window-ms`."
  ([k limit window-ms]
   (allow! k limit window-ms (System/currentTimeMillis)))
  ([k limit window-ms now-ms]
   (<= (get-in (swap! windows hit k window-ms now-ms) [k :hits]) limit)))

(defn reset-all!
  "Forgets every window. For tests and the REPL."
  []
  (reset! windows {}))
