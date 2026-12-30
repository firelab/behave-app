(ns behave.save
  (:require [behave.open                 :refer [current-worksheet-atom]]
            [behave.schema.core          :refer [all-schemas]]
            [behave.visitor.core         :as visitor]
            [behave.visitor.handlers     :as visitor-handlers]
            [clojure.java.io             :as io]
            [clojure.walk                :refer [prewalk]]
            [datascript.core             :as d]
            [datascript.impl.entity      :refer [entity?]]
            [datascript.storage.sql.core :as storage-sql]
            [datom-store.main            :as s]
            [datom-store.visitor.cache   :as cache]
            [datom-store.visitor.storage :as vs]
            [ds-schema-utils.interface   :refer [->ds-schema]]
            [file-utils.interface        :as file-utils]
            [logging.interface           :refer [exception-classes log-str request-summary]]
            [me.raynes.fs                :as fs]
            [transport.interface         :refer [clj->]])
  (:import (java.io File FileInputStream)
           (java.sql DriverManager)))

(defn- download-file [filename]
  (let [file (io/file filename)]
    (if (.exists file)
      (do (log-str "Download of " filename " has started.")
          {:status  200
           :headers {"Access-Control-Expose-Headers" "Content-Disposition"
                     "Content-Type"                  "application/x-sqlite3"
                     "Content-Disposition"           (str "attachment; filename=" filename)}
           :body    file})
      (log-str filename " not found"))))

(defn- datascript-entity->clj-map
  [entity]
  (prewalk
   (fn [x]
     (cond
       (entity? x) (dissoc (into {} x) :db/id)
       (set? x)    (vec x)
       :else       x))
   entity))

(defn- desktop-save-handler
  [{:keys [request-method params accept]}]
  (if @current-worksheet-atom
    (download-file @current-worksheet-atom)
    (let [{:keys [ws-uuid]} params
          db-file           (fs/temp-file "behave-db" ".bp7")
          sql-conn          (DriverManager/getConnection (format "jdbc:sqlite:%s" db-file))
          storage           (storage-sql/make sql-conn {:dbtype :sqlite})
          conn              (d/create-conn (->ds-schema all-schemas) {:storage storage})]

      (when (= request-method :post)
        (let [worksheet (->> (d/touch (d/entity @@s/conn [:worksheet/uuid ws-uuid]))
                             datascript-entity->clj-map)]
          (if (seq worksheet)
            (do
              (try
                (d/transact conn [worksheet])
                (catch Exception e
                  (log-str "An error occured when saving a worksheet:" (exception-classes e))
                  (io/delete-file db-file)))
              (storage-sql/close storage)
              (download-file db-file))
            (do
              ;; Clean up if worksheet is empty
              (io/delete-file db-file)
              {:status  400
               :body    (clj-> {:success false} :edn)
               :headers {"Content-Type" accept}})))))))

;;; Per-visitor mode

(defn- with-new-storage!
  "Calls `f` with a new SQLite storage on file `f`, closing it afterwards."
  [^File file f]
  (let [storage (storage-sql/make (DriverManager/getConnection (format "jdbc:sqlite:%s" file))
                                  {:dbtype :sqlite})]
    (try (f storage)
         (finally (storage-sql/close storage)))))

(defn- write-worksheet!
  "Writes worksheet `ws-uuid` of `db` to `file` as a new database. Returns
  false when `db` has no such worksheet."
  [db ws-uuid ^File file]
  (if-let [entity (and ws-uuid (d/entity db [:worksheet/uuid ws-uuid]))]
    (with-new-storage! file
      (fn [storage]
        (d/transact (d/create-conn (->ds-schema all-schemas) {:storage storage})
                    [(datascript-entity->clj-map (d/touch entity))])
        true))
    false))

(defn- write-db!
  "Writes all of `db` to `file`, as the desktop app's Save does for an
  opened file."
  [db ^File file]
  ;; `d/store` refuses a db already stored elsewhere, so copy its datoms.
  (with-new-storage! file #(d/store (d/init-db (d/datoms db :eavt) (:schema db)) %))
  true)

(defn- delete-on-close
  "An input stream on `file` that deletes it once the response has been
  sent (ring closes the body stream then)."
  [^File file]
  (proxy [FileInputStream] [file]
    (close []
      (try (proxy-super close)
           (finally (.delete file))))))

(defn- visitor-download [^File file]
  {:status  200
   :headers {"Access-Control-Expose-Headers" "Content-Disposition"
             "Content-Type"                  "application/x-sqlite3"
             "Content-Disposition"           "attachment; filename=worksheet.bp7"}
   :body    (delete-on-close file)})

(defn- visitor-save-file!
  "A private temp file holding the visitor's opened file, or their worksheet
  `ws-uuid`; nil when they have neither."
  [id ws-uuid]
  (let [data-dir (:data-dir (visitor/config))]
    (cache/with-context (visitor/visitor-cache) id false
      (fn [ctx]
        (when ctx
          (let [db   @@(:conn ctx)
                file (file-utils/private-temp-file! (vs/ensure-temp-dir! data-dir) "save-" ".bp7")]
            (try
              (if (if (visitor/opened? id)
                    (write-db! db file)
                    (write-worksheet! db ws-uuid file))
                file
                (do (.delete file) nil))
              (catch Exception e
                (.delete file)
                (throw e)))))))))

(defn- visitor-save-handler
  [{:keys [request-method params accept] :visitor/keys [id] :as req}]
  (when (= :post request-method)
    (if-not (visitor-handlers/csrf-ok? req)
      {:status 403 :headers {"Content-Type" "text/plain"} :body "Missing X-Requested-With header."}
      (if-let [file (when id (visitor-save-file! id (:ws-uuid params)))]
        (visitor-download file)
        {:status  400
         :body    (clj-> {:success false} :edn)
         :headers {"Content-Type" accept}}))))

;;; Handler

(defn save-handler
  "Checks if the current worksheet was opened, if so download the worksheet, otherwise generate a
  new sqlite db file with all the datoms related to the worksheet uuid given and download it.
  In per-visitor mode, reads only the requesting visitor's database, and the
  download's temp file (0600) is deleted once it has been sent."
  [req]
  (log-str [:save-request-received (request-summary req)])
  (if (visitor/per-visitor?)
    (visitor-save-handler req)
    (desktop-save-handler req)))
