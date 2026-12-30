(ns behave.visitor.core
  "Per-visitor mode's running state: the resolved `:worksheets` config and
  the cache of open visitor databases. [[start!]] is called once at server
  startup; until then, and always in desktop mode, [[per-visitor?]] is false."
  (:require [behave.schema.core        :refer [all-schemas]]
            [behave.visitor.config     :as config]
            [config.interface          :refer [get-config]]
            [datom-store.visitor.cache :as cache]
            [datom-store.visitor.sweep :as sweep]
            [logging.interface         :refer [log-str]])
  (:import [java.util.concurrent Executors ScheduledExecutorService ThreadFactory TimeUnit]))

(defonce ^:private state (atom nil))

(defn- daemon-scheduler ^ScheduledExecutorService []
  (Executors/newSingleThreadScheduledExecutor
   (reify ThreadFactory
     (newThread [_ r]
       (doto (Thread. ^Runnable r "behave-visitor-maintenance")
         (.setDaemon true))))))

(defn- every! [^ScheduledExecutorService scheduler minutes f]
  (.scheduleWithFixedDelay scheduler
                           ^Runnable (fn []
                                       (try (f)
                                            (catch Throwable t
                                              (log-str "Visitor maintenance failed: " (.getMessage t)))))
                           0
                           (long minutes)
                           TimeUnit/MINUTES))

(declare forget!)

(defn sweep-now!
  "Deletes expired visitor databases now (see [[sweep/sweep!]]). Returns the
  counts, or nil outside per-visitor mode."
  []
  (when-let [{:keys [config cache]} @state]
    (sweep/sweep! {:data-dir  (:data-dir config)
                   :ttl-ms    (* 60 60 1000 (:ttl-hours config))
                   :now-ms    (System/currentTimeMillis)
                   :cache     cache
                   :on-delete forget!})))

(defn stop!
  "Stops maintenance and closes every open visitor database."
  []
  (when-let [{:keys [scheduler cache]} @state]
    (.shutdownNow ^ScheduledExecutorService scheduler)
    (cache/close-all! cache)
    (reset! state nil)))

(defn start!
  "Resolves the `:worksheets` config `raw` (see [[config/resolve-config]],
  which throws on bad per-visitor config) and, in per-visitor mode, opens the
  visitor database cache and schedules its maintenance. Returns the resolved
  config."
  [raw jar-local?]
  (stop!)
  (let [cfg (config/resolve-config raw jar-local?)]
    (when (:per-visitor? cfg)
      (let [c         (cache/new-cache {:data-dir (:data-dir cfg)
                                        :schemas  all-schemas
                                        :max-open (:max-open cfg)
                                        :idle-ms  (* 60 1000 (:idle-minutes cfg))})
            scheduler (daemon-scheduler)]
        (reset! state {:config cfg :cache c :scheduler scheduler :opened (atom #{})})
        (every! scheduler 1 #(cache/evict-idle! c))
        ;; Once at startup, then every :sweep-minutes.
        (every! scheduler (:sweep-minutes cfg) #(sweep-now!))
        (log-str "Per-visitor worksheets on")))
    cfg))

(defn per-visitor?
  "True once [[start!]] has turned per-visitor mode on."
  []
  (some? @state))

(defn config
  "The resolved `:worksheets` config in per-visitor mode, else nil."
  []
  (:config @state))

(defn visitor-cache
  "The open visitor database cache in per-visitor mode, else nil."
  []
  (:cache @state))

(defn token-opts
  "Options for [[behave.visitor.token/wrap-visitor]]: nil unless per-visitor
  mode is on. The cookie is `Secure` except in dev mode (plain http)."
  []
  (when-let [{visitor-keys :keys ttl-hours :ttl-hours} (config)]
    {:keys     visitor-keys
     :ttl-secs (* 3600 ttl-hours)
     :secure?  (not= "dev" (get-config :server :mode))}))

(defn mark-opened!
  "Records that visitor `id`'s database was replaced by an opened file, so
  Save returns the whole file, as the desktop app does."
  [id]
  (some-> @state :opened (swap! conj id)))

(defn opened?
  "True when visitor `id` has opened a file (see [[mark-opened!]])."
  [id]
  (boolean (some-> @state :opened deref (contains? id))))

(defn forget!
  "Forgets per-visitor bookkeeping for `id`, once its database is gone."
  [id]
  (some-> @state :opened (swap! disj id)))
