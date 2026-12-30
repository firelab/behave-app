(ns datom-store.main
  "A Datascript store persisted to SQLite.

  State lives in a *context*: a map of `:conn`, `:storage` and `:tx-index`
  atoms. [[default-context]] is the process-wide one the desktop app uses
  (through [[conn]], [[storage]] and [[tx-index]]); [[new-context]] makes an
  independent one, e.g. one per website visitor. The single-arity forms of the
  functions below act on [[default-context]], exactly as before contexts."
  (:require [datascript.core             :as d]
            [datascript.db               :refer [datom]]
            [datascript.storage.sql.core :as storage-sql]
            [datom-utils.interface       :refer [safe-attr?
                                                 safe-deref
                                                 split-datoms
                                                 unsafe-attrs
                                                 unwrap]]
            [ds-schema-utils.interface   :refer [->ds-schema]]
            [logging.interface           :refer [log-str]]
            [me.raynes.fs                :as fs])
  (:import [java.sql DriverManager]))

;;; Helpers

(defn transact [db tx-data]
  (when (coll? tx-data)
    (d/transact (unwrap db) tx-data)))

;;; Unsafe Attributes

(defonce stored-unsafe-attrs (atom nil))

;;; Contexts

(defonce tx-index (atom (sorted-map)))
(defonce conn (atom nil))
(defonce storage (atom nil))

(def default-context
  "The process-wide context: [[conn]], [[storage]] and [[tx-index]]."
  {:conn conn :storage storage :tx-index tx-index})

(defn new-context
  "A fresh, unconnected context with its own `:conn`, `:storage` and
  `:tx-index` atoms."
  []
  {:conn (atom nil) :storage (atom nil) :tx-index (atom (sorted-map))})

;;; Transaction Index

(defn- index-tx-data! [ctx tx-data]
  (->> tx-data
       (split-datoms)
       (group-by #(nth % 3))
       (swap! (:tx-index ctx) merge)))

(defn tx-recorder
  "A `d/listen!` callback that records each transaction in `ctx`'s `:tx-index`."
  [ctx]
  (fn [{:keys [tx-data]}]
    (index-tx-data! ctx tx-data)))

(defn record-tx
  "Records a transaction report in [[default-context]]'s `:tx-index`."
  [{:keys [tx-data]}]
  (index-tx-data! default-context tx-data))

(defn build-tx-index!
  "Indexes every safe datom of `db` by transaction in `ctx`'s `:tx-index`
  ([[default-context]] when omitted)."
  ([db] (build-tx-index! default-context db))
  ([ctx db]
   (let [db (safe-deref db)]
     (as-> db %
       (d/datoms % :eavt)
       (split-datoms %)
       (filter #(safe-attr? @stored-unsafe-attrs %) %)
       (group-by (fn [d] (nth d 3)) %)
       (swap! (:tx-index ctx) merge %)))))

;;; Connection

(defn create-storage!
  "`ctx`'s SQLite storage, opened on `db-file` when it has none yet."
  ([db-file] (create-storage! default-context db-file))
  ([ctx db-file]
   (let [store-atom (:storage ctx)]
     (or @store-atom
         (let [sql-conn (DriverManager/getConnection (format "jdbc:sqlite:%s" db-file))]
           (reset! store-atom (storage-sql/make sql-conn {:dbtype :sqlite})))))))

(defn get-db-file [config]
  (str (fs/expand-home (get-in config [:store :path]))))

(defn create-conn-with-storage!
  "A connection on `ctx`'s storage for the file in `config`: restored when the
  file exists, else created empty with `schema`."
  ([config schema] (create-conn-with-storage! default-context config schema))
  ([ctx config schema]
   (let [db-file (get-db-file config)
         exists? (fs/exists? db-file)
         store   (create-storage! ctx db-file)]
     (if exists?
       (d/restore-conn store)
       (d/create-conn (->ds-schema schema) {:storage store})))))

(defn- connect-in! [ctx config schema setup-fn]
  (reset! stored-unsafe-attrs (unsafe-attrs schema))
  (let [new-conn (create-conn-with-storage! ctx config schema)]
    (when (fn? setup-fn) (setup-fn new-conn))
    (build-tx-index! ctx new-conn)
    (d/listen! new-conn :record-tx (if (identical? ctx default-context)
                                     record-tx
                                     (tx-recorder ctx)))
    new-conn))

(defn connect! [config schema & [setup-fn]]
  (connect-in! default-context config schema setup-fn))

(defn release-conn!
  "Closes `ctx`'s storage and forgets its connection ([[default-context]] when
  omitted)."
  ([] (release-conn! default-context))
  ([ctx]
   (when-let [store @(:storage ctx)]
     (storage-sql/close store)
     (reset! (:storage ctx) nil))
   (when @(:conn ctx)
     (reset! (:conn ctx) nil))))

(defn delete-db!
  "Releases `ctx` ([[default-context]] when omitted) and deletes the file in
  `config`."
  ([config] (delete-db! default-context config))
  ([ctx config]
   (release-conn! ctx)
   (fs/delete (get-db-file config))))

(defn reset-db! [config schema & [setup-fn]]
  (when (fs/exists? (get-db-file config))
    (delete-db! config))
  (connect! config schema setup-fn))

(defn context-conn
  "`ctx`'s connection, connecting it to the file in `config` first if needed."
  [ctx schemas config]
  (or @(:conn ctx)
      (reset! (:conn ctx) (connect-in! ctx config schemas nil))))

(defn default-conn [schemas & [config setup-fn]]
  (if @conn
    @conn
    (reset! conn (connect! config schemas setup-fn))))

;;; Sync datoms

(defn sync-datoms
  "Transacts `datoms` into `db`, indexing them in `ctx`'s `:tx-index`
  ([[default-context]] when omitted)."
  ([db datoms] (sync-datoms default-context db datoms))
  ([ctx db datoms]
   (let [tx-map (group-by #(nth % 3) datoms)]
     (swap! (:tx-index ctx) merge tx-map)
     (transact db (mapv (partial apply datom) datoms)))))

(defn export-datoms
  [db]
  (let [db     (safe-deref db)
        max-tx (:max-tx db)]
    (->> (d/datoms db :eavt)
         (split-datoms)
         (filter #(safe-attr? @stored-unsafe-attrs %))
         (map #(assoc % 3 max-tx)))))

(defn latest-datoms
  "Retrieves the latest transactions since `tx-id` from `ctx`'s `:tx-index`
  ([[default-context]] when omitted)."
  ([db tx-id] (latest-datoms default-context db tx-id))
  ([ctx _db tx-id]
   (let [index @(:tx-index ctx)]
     (->> (keys index)
          (filter (partial < tx-id))
          (mapcat (partial get index))
          (into [])))))

;;; Migrate

(defn- get-existing-schema
  "Retrieves all existing attributes."
  [db]
  (set (d/q '[:find [?ident ...]
              :where [?e :db/ident ?ident]]
            (safe-deref db))))

(defn migrate!
  "Adds any new attributes from `new-schema` to `db`."
  [db new-schema]
  (let [existing-schema (get-existing-schema db)
        new-schema      (as-> (map :db/ident new-schema) $
                          (set $)
                          (apply disj $ existing-schema)
                          (filter #($ (:db/ident %)) new-schema))]
    (when (seq new-schema)
      (log-str "Migrating DB with new schema: " new-schema)
      (transact db new-schema))))

;;; CRUD Operations

(defn pull [db id & [q]]
  (d/pull (safe-deref db) (or q '[*]) id))

(defn pull-many [db ids & [q]]
  (d/pull-many (safe-deref db) (or q '[*]) ids))

(defn create! [db data]
  (let [db (unwrap db)]
    (transact db [(assoc data :db/id -1)])))

(defn update! [db data]
  (let [db (unwrap db)]
    (transact db [data])))

(defn delete! [db {id :db/id}]
  (let [db (unwrap db)]
    (transact db [[:db/retractEntity id]])))

#_(map first (ns-publics 'datom-store.main))
