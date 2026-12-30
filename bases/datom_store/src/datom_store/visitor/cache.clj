(ns datom-store.visitor.cache
  "Open visitor databases, kept by visitor ID so SQLite handles stay bounded.

  [[with-context]] lends a visitor's `datom-store` context to a request.
  Concurrent requests for one visitor share one context and take turns with
  it. A context is closed
  only when no request holds it: when it has been idle for `:idle-ms`, when
  more than `:max-open` are open (least recently used first), or by
  [[close!]]. All bookkeeping happens under one lock, so a context that is
  closing is never handed out."
  (:require [datom-store.main            :as s]
            [datom-store.visitor.storage :as vs]))

(def ^:private defaults
  {:max-open 200
   :idle-ms  (* 10 60 1000)
   :clock    #(System/currentTimeMillis)})

(defn new-cache
  "An empty cache of visitor databases under `data-dir`, with `schemas` for
  new ones. Options: `:max-open` (200), `:idle-ms` (10 min), `:clock` (a
  no-arg fn returning epoch ms)."
  [{:keys [data-dir schemas] :as opts}]
  {:pre [(some? data-dir) (seq schemas)]}
  (merge defaults
         opts
         {:entries (atom {})
          :lock    (Object.)}))

(defn- close-entry! [{:keys [entries]} id]
  (s/release-conn! (:ctx (get @entries id)))
  (swap! entries dissoc id))

(defn- idle-ids
  "IDs of entries no request holds, least recently used first."
  [{:keys [entries]}]
  (->> @entries
       (filter #(zero? (:in-use (val %))))
       (sort-by #(:last-used (val %)))
       (map key)))

(defn- evict-lru! [{:keys [entries max-open] :as cache}]
  (doseq [id (take (- (count @entries) max-open) (idle-ids cache))]
    (close-entry! cache id)))

(defn- open-entry! [{:keys [entries data-dir schemas] :as cache} id now]
  (let [ctx (s/new-context)]
    (vs/open! ctx data-dir id schemas)
    (swap! entries assoc id {:ctx ctx :in-use 1 :last-used now})
    (evict-lru! cache)
    ctx))

(defn- acquire! [{:keys [entries lock clock data-dir] :as cache} id create?]
  (locking lock
    (let [now (clock)]
      (if (contains? @entries id)
        (:ctx (get (swap! entries update id #(-> %
                                                 (update :in-use inc)
                                                 (assoc :last-used now)))
                   id))
        (when (or create? (vs/existing-db-file data-dir id))
          (open-entry! cache id now))))))

(defn- release! [{:keys [entries lock clock]} id]
  (locking lock
    (when (contains? @entries id)
      (swap! entries update id #(-> %
                                    (update :in-use dec)
                                    (assoc :last-used (clock)))))))

(defn with-context
  "Calls `f` with visitor `id`'s context, opening it if needed, and returns
  its result. When the visitor has no database, `f` gets nil unless
  `create?`, which creates one. Throws when `create?` and `id` is invalid."
  [cache id create? f]
  (if-let [ctx (acquire! cache id create?)]
    (try
      ;; One request at a time per visitor: a SQLite storage shares one JDBC
      ;; connection, which concurrent transactions corrupt.
      (let [turn (:conn ctx)]
        (locking turn
          (f ctx)))
      (finally
        (release! cache id)))
    (f nil)))

(defn evict-idle!
  "Closes every context that no request holds and that has been idle for
  more than `:idle-ms`. Returns how many it closed."
  [{:keys [entries lock clock idle-ms] :as cache}]
  (locking lock
    (let [cutoff (- (clock) idle-ms)
          stale  (filter #(< (:last-used (get @entries %)) cutoff) (idle-ids cache))]
      (doseq [id stale]
        (close-entry! cache id))
      (count stale))))

(defn close!
  "Closes visitor `id`'s context if it is open and no request holds it.
  Returns false when a request holds it, else true. While the lock is held,
  `then` (if given) is called with no args, so e.g. deleting the file can't
  race a request reopening it."
  ([cache id] (close! cache id nil))
  ([{:keys [entries lock] :as cache} id then]
   (locking lock
     (let [entry (get @entries id)]
       (if (and entry (pos? (:in-use entry)))
         false
         (do (when entry (close-entry! cache id))
             (when then (then))
             true))))))

(defn close-all!
  "Closes every open context, e.g. at shutdown."
  [{:keys [entries lock] :as cache}]
  (locking lock
    (doseq [id (keys @entries)]
      (close-entry! cache id))))

(defn open-count
  "How many contexts are open."
  [{:keys [entries]}]
  (count @entries))

(defn open?
  "True when visitor `id`'s context is open."
  [{:keys [entries]} id]
  (contains? @entries id))
