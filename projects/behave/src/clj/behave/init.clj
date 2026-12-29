(ns behave.init
  (:require [behave.open                :refer [current-worksheet-atom]]
            [behave.request-log         :as request-log]
            [behave.store               :as store]
            [behave.visitor.core        :as visitor]
            [behave.visitor.handlers    :as visitor-handlers]
            [clojure.java.io            :as io]
            [config.interface           :refer [get-config load-config]]
            [datom-compressor.interface :as c]
            [datom-store.main           :as s]
            [file-utils.interface       :refer [os-path]]
            [logging.interface          :refer [log-str]]
            [transport.interface        :refer [clj-> mime->type]])
  (:import (java.io ByteArrayInputStream)))

;;; Client Tracking

(def active-clients
  "Number of connected browser windows/tabs."
  (atom 0))

(defn register-client!
  "Increments the active client count. Call on each /api/init."
  []
  (let [n (swap! active-clients inc)]
    (log-str [:CLIENTS :register n])))

;;; Helpers

(defn- resource [s]
  (.getResource (ClassLoader/getSystemClassLoader) s))

(defn init! []
  (load-config (resource "config.edn"))
  (let [config (update-in (get-config :database :config)
                          [:store :path]
                          os-path)
        ;; Test-support (parallel sharding): a per-shard server JVM sets
        ;; -Dbehave.store.path so each shard resets+connects its OWN db file. config.edn is
        ;; reloaded on every /api/init (above), so a startup-only override wouldn't survive —
        ;; the property is re-read here each init. Inert (no property) in dev/prod.
        config (if-let [p (System/getProperty "behave.store.path")]
                 (assoc-in config [:store :path] (os-path p))
                 config)]
    (log-str "LOADED CONFIG" (get-config :database :config))
    (io/make-parents (get-in config [:store :path]))
    ;; Test-only (config-gated): delete the store before reconnecting so every session
    ;; starts from an empty DB. Keeps /api/init's export-datoms tiny for cucumber runs
    ;; (the store otherwise accumulates worksheets and slows the app O(N)). The conn was
    ;; already released by init-handler, so the file is safe to delete here. Not set in
    ;; dev/prod configs ⇒ no behavior change (worksheets persist).
    (when (get-config :database :reset-on-init?)
      (io/delete-file (get-in config [:store :path]) true))
    (store/connect! config)))

(defn- desktop-init-handler [{:keys [request-method accept]}]
  (let [res-type (or (mime->type accept) :edn)]
    (when (= request-method :get)
      (register-client!)
      (s/release-conn!)
      (reset! current-worksheet-atom nil)
      (init!)
      (let [datoms (s/export-datoms @s/conn)]
        {:status  200
         :body    (if (= res-type :msgpack)
                    (ByteArrayInputStream. (c/pack datoms))
                    (clj-> datoms res-type))
         :headers {"Content-Type" accept}}))))

(defn init-handler
  "`GET /api/init`. On the desktop, reconnects the one worksheet database and
  returns all of it; in per-visitor mode, returns only this visitor's
  worksheets and touches nothing shared."
  [req]
  (log-str "Request Received:" (request-log/summary req))
  (if (visitor/per-visitor?)
    (visitor-handlers/init-handler req)
    (desktop-init-handler req)))
