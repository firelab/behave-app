(ns behave.shutdown
  "Stops the JAR's server once no browser tab is using it.

  Each open page sends a heartbeat with its own tab id every few seconds, and
  a close beacon when it goes away. The server exits once no tab is open, no
  page served is still loading (e.g. after a reload) and the start-up or
  close grace is over. A tab that goes quiet (browser crash, lost beacon)
  counts as closed after `TAB-TIMEOUT-MS`; a page that never reports in stops
  counting after `PAGE-LOAD-MS`."
  (:require [clojure.core.async :refer [<! go-loop timeout]]
            [logging.interface  :refer [log-str]]))

;;; Constants

(def ^:private CHECK-MS 2000)
(def ^:private CLOSE-GRACE-MS 5000)
(def ^:private PAGE-LOAD-MS 60000)
(def ^:private STARTUP-MS 150000)
;; Heartbeats come from a worker every 10 s, so this allows a few to go missing
(def ^:private TAB-TIMEOUT-MS 45000)

;;; State

;; nil until [[watch!]]:
;; {:tabs {id last-seen-ms}, :closed #{id ...}, :loading [served-ms ...],
;;  :hold-until ms}
(defonce ^:private *state (atom nil))

;;; Helpers

(defn- now-ms [] (System/currentTimeMillis))

(defn- hold!
  "Keeps the server up for at least `ms` from now."
  [ms]
  (when @*state
    (swap! *state update :hold-until max (+ (now-ms) ms))))

(defn- open-tabs
  "The tabs in `state` heard from within `TAB-TIMEOUT-MS` of `now`."
  [state now]
  (filter #(< (- now (val %)) TAB-TIMEOUT-MS) (:tabs state)))

(defn- unused?
  "True when `state` has no open tab, no page loading and no grace left."
  [{:keys [loading hold-until] :as state} now]
  (and (empty? (open-tabs state now))
       (not-any? #(< (- now %) PAGE-LOAD-MS) loading)
       (> now hold-until)))

(defn- seen
  "Marks tab `id` as seen at `now`. A new tab is the oldest page loading."
  [state id now]
  (cond-> (assoc-in state [:tabs id] now)
    (not (contains? (:tabs state) id)) (update :loading #(vec (rest %)))))

(defn- woke
  "Treats every tab as just seen, after the computer slept."
  [state now]
  (update state :tabs update-vals (constantly now)))

;;; Public

(defn page-served!
  "Gives a page that is being served time to load and report in. This
  replaces any start-up or close grace."
  []
  (when @*state
    (let [now (now-ms)]
      (swap! *state #(-> %
                         (update :loading conj now)
                         (update :hold-until min now))))))

(defn heartbeat-handler
  "Marks the tab `id` as open. A closed tab stays closed: its last heartbeat
  can arrive after its close beacon."
  [{{:keys [id]} :params}]
  (when (and @*state id)
    (if (contains? (:closed @*state) id)
      (log-str "Heartbeat from closed tab ignored:" id)
      (swap! *state seen id (now-ms))))
  {:status 204})

(defn close-handler
  "Marks the tab `id` as closed."
  [{{:keys [id]} :params}]
  (when @*state
    (log-str "Tab closed:" id)
    (swap! *state #(-> %
                       (update :tabs dissoc id)
                       (update :closed conj id)))
    (hold! CLOSE-GRACE-MS))
  {:status 204})

(defn watch!
  "Exits the JVM once no browser tab is left. The first tab has
  `STARTUP-MS` to open."
  []
  (reset! *state {:tabs {} :closed #{} :loading [] :hold-until (+ (now-ms) STARTUP-MS)})
  (go-loop [last-check (now-ms)]
    (<! (timeout CHECK-MS))
    (let [now (now-ms)]
      (when (> (- now last-check) (* 5 CHECK-MS))
        (log-str "Resumed after" (- now last-check) "ms, waiting for tabs to report in")
        (swap! *state woke now))
      (if (unused? @*state now)
        (do (log-str "No browser tabs open, exiting")
            (.exit (Runtime/getRuntime) 0))
        (recur now)))))
