(ns behave.server
  (:gen-class)
  (:require [behave.handlers      :refer [server-handler-stack vms-sync!]]
            [behave.shutdown      :as shutdown]
            [behave.store         :as store]
            [clojure.edn          :as edn]
            [clojure.java.browse  :refer [browse-url]]
            [clojure.java.io      :as io]
            [clojure.string       :as str]
            [config.interface     :refer [get-config load-config merge-config!]]
            [file-utils.interface :refer [os-path]]
            [logging.interface    :as l :refer [log-str]]
            [server.interface     :as server]))

(defn- server-jar?
  "True when running from a packaged JAR outside Conveyor (`java -jar`)."
  []
  (and (nil? (System/getProperty "app.dir"))
       (= "jar" (some-> (io/resource "config.edn") .getProtocol))))

#_{:clj-kondo/ignore [:missing-docstring]}
(defn init-config! []
  (load-config (io/resource "config.edn")))

(defn enrich-config!
  "Computes runtime values and merges them into loaded config."
  []
  (let [cef? (some? (System/getProperty "app.dir"))
        mode (or (get-config :server :mode)
                 (if cef? "prod" "dev"))]
    (merge-config! {:server {:mode mode}
                    :client {:jar-local? (server-jar?)}})))

;;; Database

(defn- app-version
  "The version in `version.edn` (e.g. \"v7.1.5\"), or nil."
  []
  (some-> (io/resource "version.edn") slurp edn/read-string :version str))

(defn- versioned-db-path
  "Puts the database file in a folder named for `version`, so JARs of
  different versions never share one: `~/.behave/db.sqlite` becomes
  `~/.behave/v7.1.5/db.sqlite`."
  [path version]
  (let [f (io/file path)]
    (str (io/file (.getParent f) (str/replace version #"[^A-Za-z0-9._-]" "_") (.getName f)))))

(defn- versioned-database-config
  "The configured database, moved to a per-version folder when run as a JAR."
  []
  (let [db-config (get-config :database :config)
        version   (app-version)]
    (if (and version (get-config :client :jar-local?))
      (update-in db-config [:store :path] versioned-db-path version)
      db-config)))

(defn init-db!
  "Initialize DB using configuration."
  [database-config]
  (let [database-config (update-in database-config [:store :path] os-path)]
    (log-str [:DB-CONFIG database-config])
    (io/make-parents (get-in database-config [:store :path]))
    (store/connect! database-config)))

;;; Logging

(defn- log-system-start! []
  (log-str [:SYSTEM])
  (doseq [[k v] (into {} (System/getProperties))]
    (log-str k ": " v))
  (log-str (get-config)))

(defn- start-logging! [log-opts]
  (let [log-opts (update log-opts :log-dir os-path)]
    (io/make-parents (:log-dir log-opts))
    (l/start-logging! log-opts)
    (log-system-start!)))

(defn start-server!
  "Starts the Behave7 Application server."
  []
  (init-config!)
  (enrich-config!)
  (let [mode      (get-config :server :mode)
        http-port (or (get-config :server :http-port) 8080)
        org-name  (get-config :site :org-name)
        app-name  (get-config :site :app-name)]
    (start-logging! (get-config :logging))
    (init-db! (versioned-database-config))
    (log-str (format "Starting %s %s server at http://localhost:%s" org-name app-name http-port))
    (server/start-server! {:handler (server-handler-stack {:reload? (= mode "dev") :figwheel? false})
                           :port    http-port})
    (condp = mode
      "dev"
      (vms-sync!)

      "prod"
      (when (get-config :client :jar-local?)
        (shutdown/watch!)
        (browse-url (format "http://localhost:%s" http-port))))))

(defn -main
  "Server start method."
  [& _args]
  (start-server!))

(comment
  (-main)
  (server/stop-server!))
