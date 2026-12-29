(ns behave.sync
  (:require [behave.request-log         :as request-log]
            [behave.visitor.core        :as visitor]
            [behave.visitor.handlers    :as visitor-handlers]
            [datom-compressor.interface :as c]
            [datom-store.main           :as s]
            [logging.interface          :refer [log-str]]
            [transport.interface        :refer [clj-> mime->type]])
  (:import  [java.io ByteArrayInputStream]))

(defn- desktop-sync-handler
  [{:keys [request-method params accept]}]
  (let [res-type (or (mime->type accept) :edn)]
    (condp = request-method
      :get
      (let [datoms (if (nil? (:tx params))
                     (s/export-datoms @s/conn)
                     (s/latest-datoms @s/conn (:tx params)))]
        {:status  200
         :body    (if (= res-type :msgpack)
                    (ByteArrayInputStream. (c/pack datoms))
                    (clj-> datoms res-type))
         :headers {"Content-Type" accept}})

      :post
      (try
        (let [_tx-report (s/sync-datoms s/conn (:tx-data params))]
          {:status  201
           :body    (clj-> {:success true} res-type)
           :headers {"Content-Type" accept}})
        (catch Exception e
          (log-str "Unable to sync" (count (:tx-data params)) "datoms:" (request-log/failure e))
          {:status  500
           :body    (clj-> {:success false} res-type)
           :headers {"Content-Type" accept}})))))

(defn sync-handler
  "Handler responsible for syncing Datoms to Datastore: the one worksheet
  database on the desktop, or the visitor's own in per-visitor mode."
  [req]
  (log-str "Request Received:" (request-log/summary req))
  (if (visitor/per-visitor?)
    (visitor-handlers/sync-handler req)
    (desktop-sync-handler req)))
