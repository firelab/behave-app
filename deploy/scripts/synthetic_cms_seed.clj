;;;; SYNTHETIC test data for the CMS's Datomic database. Never run against
;;;; production.
;;;;
;;;; The CMS runs every pending migration at start-up, and the migrations
;;;; assume a populated VMS database (some fail on an empty one). This script
;;;; creates the database with the current schema and marks every migration as
;;;; applied, standing in for a restored production backup in smoke tests.
;;;;
;;;; Usage (see deploy/README.org):
;;;;   java -cp /app/resources:/app/app.jar clojure.main synthetic_cms_seed.clj seed|count

(ns synthetic-cms-seed
  (:require [behave.schema.core    :refer [all-schemas]]
            [datomic-store.main    :as ds]
            [datomic.api           :as d]
            [schema-migrate.core   :as sm-core]
            [schema-migrate.runner :as runner]))

(defn- db-config
  "Returns the Datomic SQL connection settings from the environment."
  []
  {:project  (or (System/getenv "DATOMIC_DB_NAME") "behave")
   :host     (or (System/getenv "DATOMIC_SQL_HOST") "postgres")
   :user     (or (System/getenv "DATOMIC_SQL_USER") "datomic")
   :password (System/getenv "DATOMIC_SQL_PASSWORD")})

(defn- marker-count
  "Returns the number of applied-migration markers in `db`."
  [db]
  (or (d/q '[:find (count ?e) . :where [?e :bp/migration-id]] db) 0))

(defn- seed!
  "Creates the database with `all-schemas` and marks all migrations applied."
  [conn]
  (doseq [{:keys [id]} (runner/discover-migrations "migrations")
          :when        (not (runner/migration-applied? (d/db conn) id))]
    (ds/transact conn [(sm-core/->migration id)])))

(let [conn (ds/default-conn (db-config) all-schemas)]
  (when (= "seed" (first *command-line-args*))
    (seed! conn))
  (println "migration markers:" (marker-count (d/db conn)))
  (flush)
  (System/exit 0))
